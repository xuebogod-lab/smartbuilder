package com.smartbuilder.ai;

import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.ProxySelector;
import java.net.SocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Dynamic HTTP proxy selector for OpenAI-compatible API calls.
 *
 * <p>Minecraft launchers typically do not pass {@code -Djava.net.useSystemProxies=true},
 * so OpenJDK's default {@link ProxySelector} ignores OS system proxy settings (such as
 * Windows Internet Settings configured by Clash/v2rayN) and always returns DIRECT.
 * This selector resolves proxies in the following order:
 * <ol>
 *   <li>Explicit JVM/default {@link ProxySelector} returning HTTP proxy entries</li>
 *   <li>Standard environment variables ({@code HTTPS_PROXY}, {@code HTTP_PROXY}, {@code ALL_PROXY}, {@code NO_PROXY})</li>
 *   <li>Live OS system proxy settings (Windows Registry via JNA reflection or {@code reg.exe}, macOS {@code scutil --proxy})</li>
 * </ol>
 * Loopback targets are always routed directly, and the OS snapshot is cached briefly and
 * invalidated on connection failures so toggling system proxy takes effect without restarting the game.
 */
public final class SystemProxySelector extends ProxySelector {

    static final String WINDOWS_INTERNET_SETTINGS_KEY =
            "Software\\Microsoft\\Windows\\CurrentVersion\\Internet Settings";
    private static final String WINDOWS_REG_QUERY_KEY =
            "HKCU\\Software\\Microsoft\\Windows\\CurrentVersion\\Internet Settings";
    private static final long DEFAULT_CACHE_TTL_MS = 3_000L;
    private static final long PROCESS_TIMEOUT_SECONDS = 2L;

    private static final Pattern REG_LINE_PATTERN =
            Pattern.compile("^\\s+(\\S+)\\s+(REG_[A-Z_]+)\\s*(.*)$");
    private static final Pattern SCUTIL_KV_PATTERN =
            Pattern.compile("^\\s*([A-Za-z0-9_]+)\\s*:\\s*(.*)$");

    record SystemProxySnapshot(
            boolean enabled,
            @Nullable String httpProxy,
            @Nullable String httpsProxy,
            List<String> bypassRules,
            @Nullable String pacUrl,
            boolean socksOnly
    ) {
        static final SystemProxySnapshot NONE =
                new SystemProxySnapshot(false, null, null, List.of(), null, false);
    }

    private final Supplier<ProxySelector> delegateSupplier;
    private final Function<String, String> envLookup;
    private final Supplier<SystemProxySnapshot> osProxySupplier;
    private final LongSupplier clockMs;
    private final long cacheTtlMs;

    private volatile @Nullable SystemProxySnapshot cachedSnapshot;
    private volatile long cachedAtMs;
    private final Object cacheLock = new Object();
    private final Set<String> loggedNotices = ConcurrentHashMap.newKeySet();

    public static SystemProxySelector createDefault() {
        return new SystemProxySelector(
                ProxySelector::getDefault,
                System::getenv,
                SystemProxySelector::readOsSystemProxy,
                System::currentTimeMillis,
                DEFAULT_CACHE_TTL_MS
        );
    }

    SystemProxySelector(
            Supplier<ProxySelector> delegateSupplier,
            Function<String, String> envLookup,
            Supplier<SystemProxySnapshot> osProxySupplier,
            LongSupplier clockMs,
            long cacheTtlMs
    ) {
        this.delegateSupplier = delegateSupplier;
        this.envLookup = envLookup;
        this.osProxySupplier = osProxySupplier;
        this.clockMs = clockMs;
        this.cacheTtlMs = Math.max(0L, cacheTtlMs);
    }

    @Override
    public List<Proxy> select(@Nullable URI uri) {
        if (uri == null) {
            return List.of(Proxy.NO_PROXY);
        }
        String scheme = uri.getScheme();
        if (scheme == null) {
            return List.of(Proxy.NO_PROXY);
        }
        String lowerScheme = scheme.toLowerCase(Locale.ROOT);
        if (!"http".equals(lowerScheme) && !"https".equals(lowerScheme)) {
            return List.of(Proxy.NO_PROXY);
        }
        String host = uri.getHost();
        if (host == null || host.isBlank()) {
            return List.of(Proxy.NO_PROXY);
        }
        if (isLoopbackHost(host)) {
            return List.of(Proxy.NO_PROXY);
        }

        int effectivePort = uri.getPort() > 0 ? uri.getPort() : ("https".equals(lowerScheme) ? 443 : 80);

        // Priority 1: Explicit JVM / default ProxySelector (HTTP proxies only)
        List<Proxy> delegateProxies = selectFromDelegate(uri);
        if (!delegateProxies.isEmpty()) {
            return delegateProxies;
        }

        // Priority 2: Standard environment variables
        Proxy envProxy = selectFromEnvironment(lowerScheme, host, effectivePort);
        if (envProxy != null) {
            return List.of(envProxy);
        }

        // Priority 3: Live OS system proxy (with TTL cache)
        SystemProxySnapshot snapshot = getCachedOsSnapshot();
        if (!snapshot.enabled()) {
            if (snapshot.pacUrl() != null && !snapshot.pacUrl().isBlank()) {
                logOnce("pac:" + snapshot.pacUrl(),
                        "System proxy AutoConfigURL (PAC) detected while ProxyEnable=0: "
                                + snapshot.pacUrl()
                                + " (enable static system proxy HTTP port or set HTTPS_PROXY for direct Java HttpClient support)");
            }
            return List.of(Proxy.NO_PROXY);
        }

        if (matchesBypassList(host, effectivePort, snapshot.bypassRules())) {
            return List.of(Proxy.NO_PROXY);
        }

        String rawProxy = "https".equals(lowerScheme)
                ? firstNonBlank(snapshot.httpsProxy(), snapshot.httpProxy())
                : firstNonBlank(snapshot.httpProxy(), snapshot.httpsProxy());
        if (rawProxy == null) {
            if (snapshot.socksOnly()) {
                logOnce("os:socks-only",
                        "OS system proxy only configures SOCKS; JDK HttpClient requires an HTTP/mixed proxy port (e.g. Clash mixed-port).");
            }
            return List.of(Proxy.NO_PROXY);
        }

        InetSocketAddress address = parseHttpProxyAddress(rawProxy);
        if (address == null) {
            logOnce("os:unsupported:" + rawProxy,
                    "Ignoring unsupported OS proxy entry for JDK HttpClient: " + rawProxy);
            return List.of(Proxy.NO_PROXY);
        }
        return List.of(new Proxy(Proxy.Type.HTTP, address));
    }

    @Override
    public void connectFailed(URI uri, SocketAddress sa, IOException ioe) {
        invalidateCache();
        String reason = ioe != null && ioe.getMessage() != null ? ioe.getMessage() : "unknown";
        SmartBuilderDebugLog.logInfo("Proxy connection failed for " + uri + " via " + sa + ": " + reason);
    }

    /**
     * Returns a compact description of the active route for logging, e.g. {@code DIRECT} or
     * {@code HTTP 127.0.0.1:7890}.
     */
    public String describeRoute(@Nullable URI uri) {
        List<Proxy> proxies = select(uri);
        if (proxies.isEmpty()) {
            return "DIRECT";
        }
        Proxy first = proxies.get(0);
        if (first.type() == Proxy.Type.HTTP && first.address() instanceof InetSocketAddress addr) {
            return "HTTP " + addr.getHostString() + ":" + addr.getPort();
        }
        return "DIRECT";
    }

    void invalidateCache() {
        synchronized (cacheLock) {
            cachedSnapshot = null;
            cachedAtMs = 0L;
        }
    }

    private SystemProxySnapshot getCachedOsSnapshot() {
        long now = clockMs.getAsLong();
        SystemProxySnapshot current = cachedSnapshot;
        if (current != null && (now - cachedAtMs) < cacheTtlMs && now >= cachedAtMs) {
            return current;
        }
        synchronized (cacheLock) {
            now = clockMs.getAsLong();
            current = cachedSnapshot;
            if (current != null && (now - cachedAtMs) < cacheTtlMs && now >= cachedAtMs) {
                return current;
            }
            SystemProxySnapshot loaded;
            try {
                loaded = osProxySupplier.get();
                if (loaded == null) {
                    loaded = SystemProxySnapshot.NONE;
                }
            } catch (Throwable t) {
                loaded = SystemProxySnapshot.NONE;
            }
            cachedSnapshot = loaded;
            cachedAtMs = now;
            return loaded;
        }
    }

    private List<Proxy> selectFromDelegate(URI uri) {
        ProxySelector delegate;
        try {
            delegate = delegateSupplier.get();
        } catch (Throwable t) {
            return List.of();
        }
        if (delegate == null || delegate == this) {
            return List.of();
        }
        List<Proxy> raw;
        try {
            raw = delegate.select(uri);
        } catch (Throwable t) {
            return List.of();
        }
        if (raw == null || raw.isEmpty()) {
            return List.of();
        }
        List<Proxy> httpProxies = new ArrayList<>();
        for (Proxy proxy : raw) {
            if (proxy != null
                    && proxy.type() == Proxy.Type.HTTP
                    && proxy.address() instanceof InetSocketAddress) {
                httpProxies.add(proxy);
            }
        }
        return httpProxies;
    }

    private @Nullable Proxy selectFromEnvironment(String lowerScheme, String host, int port) {
        String noProxyRaw = firstNonBlank(envLookup.apply("NO_PROXY"), envLookup.apply("no_proxy"));
        if (noProxyRaw != null && !noProxyRaw.isBlank()) {
            List<String> noProxyRules = splitBypassRules(noProxyRaw, ",");
            if (matchesBypassList(host, port, noProxyRules)) {
                return Proxy.NO_PROXY;
            }
        }

        String rawProxy;
        if ("https".equals(lowerScheme)) {
            rawProxy = firstNonBlank(
                    envLookup.apply("HTTPS_PROXY"),
                    envLookup.apply("https_proxy"),
                    envLookup.apply("ALL_PROXY"),
                    envLookup.apply("all_proxy"),
                    envLookup.apply("HTTP_PROXY"),
                    envLookup.apply("http_proxy")
            );
        } else {
            rawProxy = firstNonBlank(
                    envLookup.apply("HTTP_PROXY"),
                    envLookup.apply("http_proxy"),
                    envLookup.apply("ALL_PROXY"),
                    envLookup.apply("all_proxy")
            );
        }
        if (rawProxy == null) {
            return null;
        }
        InetSocketAddress addr = parseHttpProxyAddress(rawProxy);
        if (addr == null) {
            logOnce("env:unsupported:" + rawProxy,
                    "Ignoring unsupported environment proxy for JDK HttpClient: " + rawProxy
                            + " (use an HTTP/mixed proxy port instead of SOCKS)");
            return null;
        }
        return new Proxy(Proxy.Type.HTTP, addr);
    }

    private void logOnce(String key, String message) {
        if (loggedNotices.add(key)) {
            SmartBuilderDebugLog.logInfo(message);
        }
    }

    static boolean isLoopbackHost(String host) {
        String h = stripIpv6Brackets(host.trim().toLowerCase(Locale.ROOT));
        if (h.isEmpty()) {
            return false;
        }
        if ("localhost".equals(h) || h.endsWith(".localhost")) {
            return true;
        }
        if (h.startsWith("127.") || "0.0.0.0".equals(h) || "::1".equals(h) || "0:0:0:0:0:0:0:1".equals(h)) {
            return true;
        }
        return false;
    }

    static @Nullable InetSocketAddress parseHttpProxyAddress(@Nullable String raw) {
        if (raw == null) {
            return null;
        }
        String trimmed = raw.trim();
        if (trimmed.isEmpty()) {
            return null;
        }
        String lower = trimmed.toLowerCase(Locale.ROOT);
        if (lower.startsWith("socks://")
                || lower.startsWith("socks4://")
                || lower.startsWith("socks4a://")
                || lower.startsWith("socks5://")
                || lower.startsWith("socks5h://")) {
            return null;
        }

        String candidate = trimmed.contains("://") ? trimmed : "http://" + trimmed;
        URI parsed;
        try {
            parsed = URI.create(candidate);
        } catch (IllegalArgumentException e) {
            return null;
        }

        String scheme = parsed.getScheme();
        if (scheme == null) {
            return null;
        }
        String lowerScheme = scheme.toLowerCase(Locale.ROOT);
        if (!"http".equals(lowerScheme) && !"https".equals(lowerScheme)) {
            return null;
        }

        String host = parsed.getHost();
        int port = parsed.getPort();
        if (host == null || host.isBlank() || port <= 0 || port > 65535) {
            return null;
        }
        return new InetSocketAddress(stripIpv6Brackets(host), port);
    }

    static boolean matchesBypassList(String host, int port, @Nullable List<String> rules) {
        if (rules == null || rules.isEmpty()) {
            return false;
        }
        String normalizedHost = stripIpv6Brackets(host.trim().toLowerCase(Locale.ROOT));
        for (String rawRule : rules) {
            if (rawRule == null) {
                continue;
            }
            String rule = rawRule.trim().toLowerCase(Locale.ROOT);
            if (rule.isEmpty()) {
                continue;
            }
            if ("<local>".equals(rule)) {
                if (!normalizedHost.contains(".") || isLoopbackHost(normalizedHost)) {
                    return true;
                }
                continue;
            }
            if ("*".equals(rule)) {
                return true;
            }

            // Strip optional scheme prefix like http:// or https://
            int schemeSep = rule.indexOf("://");
            if (schemeSep >= 0) {
                rule = rule.substring(schemeSep + 3);
            }
            // Strip optional path suffix
            int slashIdx = rule.indexOf('/');
            if (slashIdx >= 0) {
                rule = rule.substring(0, slashIdx);
            }
            if (rule.isEmpty()) {
                continue;
            }

            // Optional :port suffix (skip bare IPv6 literals)
            String ruleHost = rule;
            Integer rulePort = null;
            if (rule.startsWith("[")) {
                int close = rule.indexOf(']');
                if (close > 0) {
                    ruleHost = rule.substring(1, close);
                    if (close + 1 < rule.length() && rule.charAt(close + 1) == ':') {
                        rulePort = parsePort(rule.substring(close + 2));
                        if (rulePort == null) {
                            continue;
                        }
                    }
                }
            } else {
                int firstColon = rule.indexOf(':');
                int lastColon = rule.lastIndexOf(':');
                if (firstColon >= 0 && firstColon == lastColon) {
                    ruleHost = rule.substring(0, firstColon);
                    rulePort = parsePort(rule.substring(firstColon + 1));
                    if (rulePort == null) {
                        continue;
                    }
                }
            }

            if (rulePort != null && rulePort != port) {
                continue;
            }
            if (ruleHost.isEmpty()) {
                continue;
            }

            if (ruleHost.startsWith(".") && !ruleHost.contains("*") && !ruleHost.contains("?")) {
                String suffix = ruleHost.substring(1);
                if (normalizedHost.equals(suffix) || normalizedHost.endsWith(ruleHost)) {
                    return true;
                }
                continue;
            }

            if (wildcardMatch(normalizedHost, ruleHost)) {
                return true;
            }
        }
        return false;
    }

    private static boolean wildcardMatch(String text, String pattern) {
        if (!pattern.contains("*") && !pattern.contains("?")) {
            return text.equals(pattern);
        }
        int ti = 0;
        int pi = 0;
        int starIdx = -1;
        int matchIdx = 0;
        while (ti < text.length()) {
            if (pi < pattern.length() && (pattern.charAt(pi) == '?' || pattern.charAt(pi) == text.charAt(ti))) {
                ti++;
                pi++;
            } else if (pi < pattern.length() && pattern.charAt(pi) == '*') {
                starIdx = pi++;
                matchIdx = ti;
            } else if (starIdx != -1) {
                pi = starIdx + 1;
                ti = ++matchIdx;
            } else {
                return false;
            }
        }
        while (pi < pattern.length() && pattern.charAt(pi) == '*') {
            pi++;
        }
        return pi == pattern.length();
    }

    static SystemProxySnapshot readOsSystemProxy() {
        String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
        if (os.contains("win")) {
            return readWindowsSystemProxy();
        }
        if (os.contains("mac")) {
            return readMacSystemProxy();
        }
        return SystemProxySnapshot.NONE;
    }

    static SystemProxySnapshot readWindowsSystemProxy() {
        SystemProxySnapshot jnaResult = readWindowsSystemProxyViaJna();
        if (jnaResult != null) {
            return jnaResult;
        }
        String output = runProcess(
                List.of("reg.exe", "query", WINDOWS_REG_QUERY_KEY),
                PROCESS_TIMEOUT_SECONDS
        );
        if (output == null || output.isBlank()) {
            return SystemProxySnapshot.NONE;
        }
        return parseWindowsRegQueryOutput(output);
    }

    private static @Nullable SystemProxySnapshot readWindowsSystemProxyViaJna() {
        try {
            Class<?> advapiClass = Class.forName("com.sun.jna.platform.win32.Advapi32Util");
            Class<?> winRegClass = Class.forName("com.sun.jna.platform.win32.WinReg");
            Class<?> hkeyClass = Class.forName("com.sun.jna.platform.win32.WinReg$HKEY");
            Field hkcuField = winRegClass.getField("HKEY_CURRENT_USER");
            Object hkcu = hkcuField.get(null);

            Method valueExists = advapiClass.getMethod("registryValueExists", hkeyClass, String.class, String.class);
            Method getInt = advapiClass.getMethod("registryGetIntValue", hkeyClass, String.class, String.class);
            Method getString = advapiClass.getMethod("registryGetStringValue", hkeyClass, String.class, String.class);

            int proxyEnable = 0;
            if (Boolean.TRUE.equals(valueExists.invoke(null, hkcu, WINDOWS_INTERNET_SETTINGS_KEY, "ProxyEnable"))) {
                proxyEnable = (Integer) getInt.invoke(null, hkcu, WINDOWS_INTERNET_SETTINGS_KEY, "ProxyEnable");
            }
            String proxyServer = null;
            if (Boolean.TRUE.equals(valueExists.invoke(null, hkcu, WINDOWS_INTERNET_SETTINGS_KEY, "ProxyServer"))) {
                proxyServer = (String) getString.invoke(null, hkcu, WINDOWS_INTERNET_SETTINGS_KEY, "ProxyServer");
            }
            String proxyOverride = null;
            if (Boolean.TRUE.equals(valueExists.invoke(null, hkcu, WINDOWS_INTERNET_SETTINGS_KEY, "ProxyOverride"))) {
                proxyOverride = (String) getString.invoke(null, hkcu, WINDOWS_INTERNET_SETTINGS_KEY, "ProxyOverride");
            }
            String autoConfigUrl = null;
            if (Boolean.TRUE.equals(valueExists.invoke(null, hkcu, WINDOWS_INTERNET_SETTINGS_KEY, "AutoConfigURL"))) {
                autoConfigUrl = (String) getString.invoke(null, hkcu, WINDOWS_INTERNET_SETTINGS_KEY, "AutoConfigURL");
            }
            return parseWindowsProxySettings(proxyEnable, proxyServer, proxyOverride, autoConfigUrl);
        } catch (Throwable ignored) {
            return null;
        }
    }

    static SystemProxySnapshot parseWindowsRegQueryOutput(String stdout) {
        if (stdout == null || stdout.isBlank()) {
            return SystemProxySnapshot.NONE;
        }
        int proxyEnable = 0;
        String proxyServer = null;
        String proxyOverride = null;
        String autoConfigUrl = null;

        String[] lines = stdout.split("\\r?\\n");
        for (String line : lines) {
            Matcher matcher = REG_LINE_PATTERN.matcher(line);
            if (!matcher.matches()) {
                continue;
            }
            String name = matcher.group(1);
            String value = matcher.group(3) != null ? matcher.group(3).trim() : "";
            switch (name) {
                case "ProxyEnable" -> proxyEnable = parseWindowsDword(value);
                case "ProxyServer" -> proxyServer = value;
                case "ProxyOverride" -> proxyOverride = value;
                case "AutoConfigURL" -> autoConfigUrl = value;
                default -> { }
            }
        }
        return parseWindowsProxySettings(proxyEnable, proxyServer, proxyOverride, autoConfigUrl);
    }

    static SystemProxySnapshot parseWindowsProxySettings(
            int proxyEnable,
            @Nullable String proxyServer,
            @Nullable String proxyOverride,
            @Nullable String autoConfigUrl
    ) {
        String pac = (autoConfigUrl != null && !autoConfigUrl.isBlank()) ? autoConfigUrl.trim() : null;
        if (proxyEnable == 0) {
            return new SystemProxySnapshot(false, null, null, List.of(), pac, false);
        }
        if (proxyServer == null || proxyServer.isBlank()) {
            return new SystemProxySnapshot(false, null, null, List.of(), pac, false);
        }

        String raw = proxyServer.trim();
        String httpProxy = null;
        String httpsProxy = null;
        boolean sawSocks = false;

        if (raw.contains("=")) {
            for (String part : raw.split(";")) {
                String entry = part.trim();
                int eq = entry.indexOf('=');
                if (eq <= 0) {
                    continue;
                }
                String key = entry.substring(0, eq).trim().toLowerCase(Locale.ROOT);
                String val = entry.substring(eq + 1).trim();
                if (val.isEmpty()) {
                    continue;
                }
                switch (key) {
                    case "http" -> httpProxy = val;
                    case "https" -> httpsProxy = val;
                    case "socks" -> sawSocks = true;
                    default -> { }
                }
            }
        } else {
            if (parseHttpProxyAddress(raw) != null) {
                httpProxy = raw;
                httpsProxy = raw;
            } else if (raw.toLowerCase(Locale.ROOT).startsWith("socks")) {
                sawSocks = true;
            }
        }

        boolean socksOnly = (httpProxy == null && httpsProxy == null && sawSocks);
        List<String> bypassRules = splitBypassRules(proxyOverride, ";");
        return new SystemProxySnapshot(true, httpProxy, httpsProxy, bypassRules, pac, socksOnly);
    }

    static SystemProxySnapshot readMacSystemProxy() {
        String output = runProcess(List.of("scutil", "--proxy"), PROCESS_TIMEOUT_SECONDS);
        if (output == null || output.isBlank()) {
            return SystemProxySnapshot.NONE;
        }
        return parseMacScutilOutput(output);
    }

    static SystemProxySnapshot parseMacScutilOutput(String stdout) {
        if (stdout == null || stdout.isBlank()) {
            return SystemProxySnapshot.NONE;
        }
        boolean httpEnable = false;
        String httpHost = null;
        String httpPort = null;
        boolean httpsEnable = false;
        String httpsHost = null;
        String httpsPort = null;
        String pacUrl = null;
        boolean inExceptions = false;
        List<String> exceptions = new ArrayList<>();

        for (String line : stdout.split("\\r?\\n")) {
            String trimmed = line.trim();
            if (inExceptions) {
                if (trimmed.equals("}")) {
                    inExceptions = false;
                    continue;
                }
                Matcher exMatcher = SCUTIL_KV_PATTERN.matcher(trimmed);
                if (exMatcher.matches()) {
                    String val = exMatcher.group(2).trim();
                    if (!val.isEmpty()) {
                        exceptions.add(val);
                    }
                }
                continue;
            }
            Matcher matcher = SCUTIL_KV_PATTERN.matcher(trimmed);
            if (!matcher.matches()) {
                continue;
            }
            String key = matcher.group(1);
            String val = matcher.group(2).trim();
            switch (key) {
                case "HTTPEnable" -> httpEnable = "1".equals(val);
                case "HTTPProxy" -> httpHost = val;
                case "HTTPPort" -> httpPort = val;
                case "HTTPSEnable" -> httpsEnable = "1".equals(val);
                case "HTTPSProxy" -> httpsHost = val;
                case "HTTPSPort" -> httpsPort = val;
                case "ProxyAutoConfigURLString" -> pacUrl = val.isEmpty() ? null : val;
                case "ExceptionsList" -> {
                    if (val.startsWith("<array>")) {
                        inExceptions = true;
                    }
                }
                default -> { }
            }
        }

        String httpProxy = (httpEnable && isNonBlank(httpHost) && isNonBlank(httpPort))
                ? formatHostPort(httpHost, httpPort) : null;
        String httpsProxy = (httpsEnable && isNonBlank(httpsHost) && isNonBlank(httpsPort))
                ? formatHostPort(httpsHost, httpsPort) : null;
        boolean enabled = (httpProxy != null || httpsProxy != null);
        return new SystemProxySnapshot(enabled, httpProxy, httpsProxy, exceptions, pacUrl, false);
    }

    private static String formatHostPort(String host, String port) {
        String cleanHost = host.trim();
        if (cleanHost.contains(":") && !cleanHost.startsWith("[")) {
            cleanHost = "[" + cleanHost + "]";
        }
        return cleanHost + ":" + port.trim();
    }

    private static int parseWindowsDword(String raw) {
        String s = raw.trim().toLowerCase(Locale.ROOT);
        if (s.isEmpty()) {
            return 0;
        }
        try {
            if (s.startsWith("0x")) {
                return Integer.parseInt(s.substring(2), 16);
            }
            return Integer.parseInt(s);
        } catch (NumberFormatException ignored) {
            return 0;
        }
    }

    private static @Nullable Integer parsePort(String raw) {
        try {
            int p = Integer.parseInt(raw.trim());
            return (p > 0 && p <= 65535) ? p : null;
        } catch (NumberFormatException ignored) {
            return null;
        }
    }

    private static List<String> splitBypassRules(@Nullable String raw, String separatorRegex) {
        if (raw == null || raw.isBlank()) {
            return List.of();
        }
        List<String> list = new ArrayList<>();
        for (String item : raw.split(separatorRegex)) {
            String trimmed = item.trim();
            if (!trimmed.isEmpty()) {
                list.add(trimmed);
            }
        }
        return List.copyOf(list);
    }

    private static @Nullable String runProcess(List<String> command, long timeoutSeconds) {
        Process process = null;
        try {
            process = new ProcessBuilder(command)
                    .redirectErrorStream(false)
                    .start();
            try (InputStream in = process.getInputStream()) {
                byte[] buffer = new byte[4096];
                StringBuilder sb = new StringBuilder();
                long deadlineNanos = System.nanoTime() + TimeUnit.SECONDS.toNanos(timeoutSeconds);
                while (System.nanoTime() < deadlineNanos) {
                    while (in.available() > 0) {
                        int n = in.read(buffer);
                        if (n <= 0) {
                            break;
                        }
                        sb.append(new String(buffer, 0, n, StandardCharsets.UTF_8));
                    }
                    if (process.waitFor(20L, TimeUnit.MILLISECONDS)) {
                        int n;
                        while ((n = in.read(buffer)) > 0) {
                            sb.append(new String(buffer, 0, n, StandardCharsets.UTF_8));
                        }
                        return process.exitValue() == 0 ? sb.toString() : null;
                    }
                }
                return null;
            }
        } catch (Throwable ignored) {
            return null;
        } finally {
            if (process != null && process.isAlive()) {
                process.destroyForcibly();
            }
        }
    }

    private static String stripIpv6Brackets(String host) {
        if (host.startsWith("[") && host.endsWith("]") && host.length() > 2) {
            return host.substring(1, host.length() - 1);
        }
        return host;
    }

    private static boolean isNonBlank(@Nullable String s) {
        return s != null && !s.isBlank();
    }

    private static @Nullable String firstNonBlank(String... candidates) {
        for (String c : candidates) {
            if (c != null && !c.isBlank()) {
                return c.trim();
            }
        }
        return null;
    }
}
