package com.smartbuilder.ai.mcp;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonObject;
import com.smartbuilder.ai.SmartBuilderDebugLog;
import com.smartbuilder.config.SmartBuilderConfig;
import org.jetbrains.annotations.Nullable;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Lightweight pure-java.base loopback HTTP/1.1 server exposing SmartBuilder's MCP endpoint on 127.0.0.1.
 * Avoids com.sun.net.httpserver so it works cleanly under ModLauncher/JPMS on both Forge 1.20.1 and NeoForge 1.21.1.
 */
public final class LocalMcpServer {
    private static final int MAX_BODY_BYTES = 16 * 1024 * 1024;
    private static final int MAX_HEADER_BYTES = 64 * 1024;
    private static final Gson PRETTY_GSON = new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create();

    private static final Object GLOBAL_LOCK = new Object();
    private static final AtomicInteger TICK_COUNTER = new AtomicInteger();
    @Nullable private static LocalMcpServer activeServer;
    private static int configuredPort = -1;
    private static String configuredToken = "";
    private static String lastError = "";

    static {
        Runtime.getRuntime().addShutdownHook(new Thread(LocalMcpServer::stopGlobal, "SmartBuilder-MCP-Shutdown"));
    }

    private final int requestedPort;
    private final String authToken;
    private final LocalMcpProtocol protocol;
    private final String sessionId = UUID.randomUUID().toString();
    private final ServerSocket serverSocket;
    private final ExecutorService workers;
    private final Thread acceptThread;
    private volatile boolean running = true;

    public LocalMcpServer(int port, @Nullable String authToken, LocalMcpSessionBridge bridge) throws IOException {
        this.requestedPort = port;
        this.authToken = authToken == null ? "" : authToken.trim();
        this.protocol = new LocalMcpProtocol(bridge);
        this.serverSocket = new ServerSocket(port, 16, InetAddress.getByAddress(new byte[]{127, 0, 0, 1}));
        this.workers = Executors.newFixedThreadPool(4, r -> {
            Thread t = new Thread(r, "SmartBuilder-MCP-Worker");
            t.setDaemon(true);
            return t;
        });
        this.acceptThread = new Thread(this::acceptLoop, "SmartBuilder-MCP-Accept");
        this.acceptThread.setDaemon(true);
        this.acceptThread.start();
    }

    public int getBoundPort() {
        return serverSocket.getLocalPort();
    }

    public boolean isAlive() {
        return running && !serverSocket.isClosed();
    }

    public void close() {
        running = false;
        try {
            serverSocket.close();
        } catch (IOException ignored) {
        }
        workers.shutdownNow();
    }

    private void acceptLoop() {
        while (running && !serverSocket.isClosed()) {
            try {
                Socket socket = serverSocket.accept();
                socket.setSoTimeout(30_000);
                workers.submit(() -> handleConnection(socket));
            } catch (SocketException closed) {
                break;
            } catch (IOException e) {
                if (running) SmartBuilderDebugLog.logError("Local MCP accept error", e);
            }
        }
    }

    private void handleConnection(Socket socket) {
        try (Socket s = socket;
             InputStream rawIn = new BufferedInputStream(s.getInputStream());
             OutputStream out = s.getOutputStream()) {
            HttpRequest req = readRequest(rawIn);
            if (req == null) return;
            if (req.tooLarge) {
                writeHttp(out, 413, "Payload Too Large", "application/json; charset=utf-8",
                        "{\"error\":\"Request body exceeds 16MB limit\"}");
                return;
            }
            if (!isLoopbackHost(req.headers.get("host"))) {
                writeHttp(out, 403, "Forbidden", "application/json; charset=utf-8",
                        "{\"error\":\"Forbidden Host header\"}");
                return;
            }
            String origin = req.headers.get("origin");
            if (origin != null && !origin.isBlank() && !isLoopbackOrigin(origin)) {
                writeHttp(out, 403, "Forbidden", "application/json; charset=utf-8",
                        "{\"error\":\"Forbidden Origin header\"}");
                return;
            }
            if (!authToken.isEmpty()) {
                String auth = req.headers.get("authorization");
                if (auth == null || !auth.equals("Bearer " + authToken)) {
                    writeHttp(out, 401, "Unauthorized", "application/json; charset=utf-8",
                            "{\"error\":\"Unauthorized\"}");
                    return;
                }
            }

            if ("GET".equals(req.method) && "/health".equals(req.path)) {
                JsonObject health = new JsonObject();
                health.addProperty("ok", true);
                health.addProperty("server", LocalMcpProtocol.SERVER_NAME);
                health.addProperty("version", LocalMcpProtocol.SERVER_VERSION);
                health.addProperty("port", getBoundPort());
                writeHttp(out, 200, "OK", "application/json; charset=utf-8", PRETTY_GSON.toJson(health));
                return;
            }

            if ("POST".equals(req.method) && ("/mcp".equals(req.path) || "/mcp/".equals(req.path))) {
                LocalMcpProtocol.HttpOutcome outcome = protocol.handle(req.body);
                if (outcome.jsonBody() == null) {
                    writeHttp(out, outcome.statusCode(), "Accepted", null, null, sessionId);
                } else {
                    writeHttp(out, outcome.statusCode(), "OK", "application/json; charset=utf-8",
                            outcome.jsonBody(), sessionId);
                }
                return;
            }

            writeHttp(out, 404, "Not Found", "application/json; charset=utf-8",
                    "{\"error\":\"Not Found\"}");
        } catch (Exception e) {
            SmartBuilderDebugLog.logError("Local MCP connection error", e);
        }
    }

    private record HttpRequest(String method, String path, Map<String, String> headers, String body, boolean tooLarge) {}

    @Nullable
    private static HttpRequest readRequest(InputStream in) throws IOException {
        ByteArrayOutputStream headerBuf = new ByteArrayOutputStream();
        int matched = 0; // tracks \r\n\r\n
        while (headerBuf.size() < MAX_HEADER_BYTES) {
            int b = in.read();
            if (b == -1) return null;
            headerBuf.write(b);
            if ((matched == 0 || matched == 2) && b == '\r') matched++;
            else if ((matched == 1 || matched == 3) && b == '\n') matched++;
            else if (b == '\r') matched = 1;
            else matched = 0;
            if (matched == 4) break;
        }
        if (matched < 4) return null;

        String headerText = headerBuf.toString(StandardCharsets.ISO_8859_1);
        String[] lines = headerText.split("\r\n");
        if (lines.length == 0 || lines[0].isBlank()) return null;
        String[] reqLine = lines[0].split(" ");
        if (reqLine.length < 2) return null;
        String method = reqLine[0].trim().toUpperCase(Locale.ROOT);
        String rawTarget = reqLine[1].trim();
        int q = rawTarget.indexOf('?');
        String path = q >= 0 ? rawTarget.substring(0, q) : rawTarget;

        Map<String, String> headers = new HashMap<>();
        for (int i = 1; i < lines.length; i++) {
            String line = lines[i];
            int colon = line.indexOf(':');
            if (colon <= 0) continue;
            headers.put(line.substring(0, colon).trim().toLowerCase(Locale.ROOT),
                    line.substring(colon + 1).trim());
        }

        String te = headers.getOrDefault("transfer-encoding", "").toLowerCase(Locale.ROOT);
        byte[] bodyBytes;
        if (te.contains("chunked")) {
            ByteArrayOutputStream bodyBuf = new ByteArrayOutputStream();
            while (true) {
                String sizeLine = readAsciiLine(in);
                if (sizeLine == null) break;
                int semi = sizeLine.indexOf(';');
                String hex = (semi >= 0 ? sizeLine.substring(0, semi) : sizeLine).trim();
                int chunkSize;
                try {
                    chunkSize = Integer.parseInt(hex, 16);
                } catch (NumberFormatException e) {
                    return null;
                }
                if (chunkSize == 0) {
                    readAsciiLine(in); // trailing CRLF
                    break;
                }
                if (bodyBuf.size() + chunkSize > MAX_BODY_BYTES) {
                    return new HttpRequest(method, path, headers, "", true);
                }
                byte[] chunk = readExactly(in, chunkSize);
                bodyBuf.write(chunk);
                readAsciiLine(in); // chunk CRLF
            }
            bodyBytes = bodyBuf.toByteArray();
        } else {
            int contentLength = 0;
            String cl = headers.get("content-length");
            if (cl != null && !cl.isEmpty()) {
                try {
                    contentLength = Integer.parseInt(cl.trim());
                } catch (NumberFormatException e) {
                    return null;
                }
            }
            if (contentLength < 0 || contentLength > MAX_BODY_BYTES) {
                return new HttpRequest(method, path, headers, "", true);
            }
            bodyBytes = contentLength == 0 ? new byte[0] : readExactly(in, contentLength);
        }

        return new HttpRequest(method, path, headers, new String(bodyBytes, StandardCharsets.UTF_8), false);
    }

    @Nullable
    private static String readAsciiLine(InputStream in) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        int prev = -1;
        while (out.size() < 4096) {
            int b = in.read();
            if (b == -1) return out.size() == 0 ? null : out.toString(StandardCharsets.ISO_8859_1);
            if (b == '\n') {
                String line = out.toString(StandardCharsets.ISO_8859_1);
                return prev == '\r' && !line.isEmpty() ? line.substring(0, line.length() - 1) : line;
            }
            out.write(b);
            prev = b;
        }
        return out.toString(StandardCharsets.ISO_8859_1);
    }

    private static byte[] readExactly(InputStream in, int length) throws IOException {
        byte[] buf = new byte[length];
        int offset = 0;
        while (offset < length) {
            int read = in.read(buf, offset, length - offset);
            if (read == -1) break;
            offset += read;
        }
        if (offset == length) return buf;
        byte[] trimmed = new byte[offset];
        System.arraycopy(buf, 0, trimmed, 0, offset);
        return trimmed;
    }

    private static void writeHttp(OutputStream out, int status, String reason,
                                  @Nullable String contentType, @Nullable String body) throws IOException {
        writeHttp(out, status, reason, contentType, body, null);
    }

    private static void writeHttp(OutputStream out, int status, String reason,
                                  @Nullable String contentType, @Nullable String body,
                                  @Nullable String mcpSessionId) throws IOException {
        byte[] bytes = body == null ? new byte[0] : body.getBytes(StandardCharsets.UTF_8);
        StringBuilder sb = new StringBuilder();
        sb.append("HTTP/1.1 ").append(status).append(' ').append(reason).append("\r\n");
        if (contentType != null) sb.append("Content-Type: ").append(contentType).append("\r\n");
        if (mcpSessionId != null) sb.append("Mcp-Session-Id: ").append(mcpSessionId).append("\r\n");
        sb.append("Content-Length: ").append(bytes.length).append("\r\n");
        sb.append("Connection: close\r\n\r\n");
        out.write(sb.toString().getBytes(StandardCharsets.ISO_8859_1));
        if (bytes.length > 0) out.write(bytes);
        out.flush();
    }

    static boolean isLoopbackHost(@Nullable String hostHeader) {
        if (hostHeader == null || hostHeader.isBlank()) return false;
        String host = hostHeader.trim().toLowerCase(Locale.ROOT);
        if (host.startsWith("[::1]")) {
            return host.equals("[::1]") || host.startsWith("[::1]:");
        }
        int colon = host.indexOf(':');
        String hostname = colon >= 0 ? host.substring(0, colon) : host;
        return "127.0.0.1".equals(hostname) || "localhost".equals(hostname);
    }

    static boolean isLoopbackOrigin(String origin) {
        try {
            URI uri = URI.create(origin.trim());
            String host = uri.getHost();
            if (host == null) return false;
            String lower = host.toLowerCase(Locale.ROOT);
            return "127.0.0.1".equals(lower) || "localhost".equals(lower) || "::1".equals(lower) || "[::1]".equals(lower);
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    // ==================== Global Minecraft Client Lifecycle ====================

    public static void tickSyncWithConfig() {
        if (TICK_COUNTER.incrementAndGet() % 20 != 0) return;
        syncWithConfig();
    }

    public static void syncWithConfig() {
        if (!SmartBuilderConfig.CLIENT_SPEC.isLoaded()) return;
        boolean enabled = SmartBuilderConfig.CLIENT.localMcpMode.get();
        int port = SmartBuilderConfig.CLIENT.localMcpPort.get();
        String token = SmartBuilderConfig.CLIENT.localMcpToken.get();
        String safeToken = token == null ? "" : token.trim();
        synchronized (GLOBAL_LOCK) {
            if (!enabled) {
                stopLocked();
                lastError = "";
                return;
            }
            if (activeServer != null && activeServer.isAlive()
                    && configuredPort == port && configuredToken.equals(safeToken)) {
                return;
            }
            stopLocked();
            try {
                activeServer = new LocalMcpServer(port, safeToken, LocalMcpSessionBridge.minecraftDefault());
                configuredPort = port;
                configuredToken = safeToken;
                lastError = "";
                SmartBuilderDebugLog.logInfo("Local MCP Server listening on http://127.0.0.1:" + activeServer.getBoundPort() + "/mcp");
            } catch (IOException e) {
                lastError = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
                SmartBuilderDebugLog.logError("Failed to start Local MCP Server on port " + port, e);
            }
        }
    }

    public static void stopGlobal() {
        synchronized (GLOBAL_LOCK) {
            stopLocked();
        }
    }

    private static void stopLocked() {
        if (activeServer != null) {
            activeServer.close();
            activeServer = null;
            configuredPort = -1;
            configuredToken = "";
        }
    }

    public static boolean isRunning() {
        synchronized (GLOBAL_LOCK) {
            return activeServer != null && activeServer.isAlive();
        }
    }

    public static int getActivePort() {
        synchronized (GLOBAL_LOCK) {
            return activeServer != null ? activeServer.getBoundPort() : -1;
        }
    }

    public static String getLastError() {
        synchronized (GLOBAL_LOCK) {
            return lastError;
        }
    }

    public static String buildClientConfigSnippet(int port, @Nullable String token) {
        Map<String, Object> server = new LinkedHashMap<>();
        server.put("url", "http://127.0.0.1:" + port + "/mcp");
        if (token != null && !token.isBlank()) {
            Map<String, String> headers = new LinkedHashMap<>();
            headers.put("Authorization", "Bearer " + token.trim());
            server.put("headers", headers);
        }
        Map<String, Object> servers = new LinkedHashMap<>();
        servers.put("smartbuilder", server);
        Map<String, Object> root = new LinkedHashMap<>();
        root.put("mcpServers", servers);
        return PRETTY_GSON.toJson(root);
    }
}
