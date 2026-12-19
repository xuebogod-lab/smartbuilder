package com.smartbuilder.ai;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.ProxySelector;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class SystemProxySelectorTest {

    private static ProxySelector directDelegate() {
        return new ProxySelector() {
            @Override
            public List<Proxy> select(URI uri) {
                return List.of(Proxy.NO_PROXY);
            }

            @Override
            public void connectFailed(URI uri, SocketAddress sa, IOException ioe) {}
        };
    }

    private static ProxySelector fixedDelegate(List<Proxy> proxies) {
        return new ProxySelector() {
            @Override
            public List<Proxy> select(URI uri) {
                return proxies;
            }

            @Override
            public void connectFailed(URI uri, SocketAddress sa, IOException ioe) {}
        };
    }

    private static SystemProxySelector selectorWith(
            ProxySelector delegate,
            Map<String, String> env,
            SystemProxySelector.SystemProxySnapshot snapshot
    ) {
        return new SystemProxySelector(
                () -> delegate,
                env::get,
                () -> snapshot,
                () -> 1_000L,
                3_000L
        );
    }

    @Test
    void parsesWindowsProxyFormatsIncludingMultiProtocolAndSocksOnly() {
        var single = SystemProxySelector.parseWindowsProxySettings(
                1, "127.0.0.1:7890", "localhost;127.*;*.local;<local>", null);
        assertTrue(single.enabled());
        assertEquals("127.0.0.1:7890", single.httpProxy());
        assertEquals("127.0.0.1:7890", single.httpsProxy());
        assertFalse(single.socksOnly());

        var withScheme = SystemProxySelector.parseWindowsProxySettings(
                1, "http://127.0.0.1:7897", "", null);
        assertTrue(withScheme.enabled());
        assertEquals("http://127.0.0.1:7897", withScheme.httpProxy());
        assertEquals("http://127.0.0.1:7897", withScheme.httpsProxy());

        var multi = SystemProxySelector.parseWindowsProxySettings(
                1, "http=127.0.0.1:7890;https=127.0.0.1:7891;socks=127.0.0.1:7892", "", null);
        assertTrue(multi.enabled());
        assertEquals("127.0.0.1:7890", multi.httpProxy());
        assertEquals("127.0.0.1:7891", multi.httpsProxy());
        assertFalse(multi.socksOnly());

        var httpAndSocks = SystemProxySelector.parseWindowsProxySettings(
                1, "http=127.0.0.1:7890;socks=127.0.0.1:7891", "", null);
        var sel = selectorWith(directDelegate(), Map.of(), httpAndSocks);
        assertEquals("HTTP 127.0.0.1:7890", sel.describeRoute(URI.create("https://api.openai.com/v1/responses")));

        var socksOnly = SystemProxySelector.parseWindowsProxySettings(
                1, "socks=127.0.0.1:1080", "", null);
        assertTrue(socksOnly.enabled());
        assertTrue(socksOnly.socksOnly());
        assertEquals("DIRECT", selectorWith(directDelegate(), Map.of(), socksOnly)
                .describeRoute(URI.create("https://api.openai.com/v1/responses")));

        var disabled = SystemProxySelector.parseWindowsProxySettings(
                0, "127.0.0.1:7890", "", "http://127.0.0.1/pac");
        assertFalse(disabled.enabled());
        assertEquals("http://127.0.0.1/pac", disabled.pacUrl());
        assertEquals("DIRECT", selectorWith(directDelegate(), Map.of(), disabled)
                .describeRoute(URI.create("https://api.openai.com/v1/responses")));
    }

    @Test
    void respectsBypassListAndAlwaysBypassesLoopback() {
        var snapshot = SystemProxySelector.parseWindowsProxySettings(
                1,
                "127.0.0.1:7890",
                "localhost;127.*;192.168.*;10.*;172.16.*;*.local;<local>;.internal.corp",
                null
        );
        var sel = selectorWith(directDelegate(), Map.of(), snapshot);

        assertEquals("HTTP 127.0.0.1:7890", sel.describeRoute(URI.create("https://api.openai.com/v1/chat/completions")));
        assertEquals("DIRECT", sel.describeRoute(URI.create("http://localhost:11434/v1/chat/completions")));
        assertEquals("DIRECT", sel.describeRoute(URI.create("http://127.0.0.1:25585/mcp")));
        assertEquals("DIRECT", sel.describeRoute(URI.create("http://[::1]:11434/v1/models")));
        assertEquals("DIRECT", sel.describeRoute(URI.create("http://192.168.1.50:8000/v1/models")));
        assertEquals("DIRECT", sel.describeRoute(URI.create("http://10.0.0.2:8000/v1/models")));
        assertEquals("DIRECT", sel.describeRoute(URI.create("http://172.16.5.9:8000/v1/models")));
        assertEquals("DIRECT", sel.describeRoute(URI.create("http://nas.local:8080/api")));
        assertEquals("DIRECT", sel.describeRoute(URI.create("http://intranet:8080/api")));
        assertEquals("DIRECT", sel.describeRoute(URI.create("https://api.internal.corp/v1/models")));

        // Even with empty bypass rules, loopback is always direct
        var noBypass = SystemProxySelector.parseWindowsProxySettings(1, "127.0.0.1:7890", "", null);
        var selNoBypass = selectorWith(directDelegate(), Map.of(), noBypass);
        assertEquals("DIRECT", selNoBypass.describeRoute(URI.create("http://127.0.0.1:11434/v1/models")));
        assertEquals("DIRECT", selNoBypass.describeRoute(URI.create("http://localhost:11434/v1/models")));
        assertEquals("DIRECT", selNoBypass.describeRoute(URI.create("http://[::1]:11434/v1/models")));
    }

    @Test
    void parsesWindowsRegQueryOutput() {
        String regOutput = """
                HKEY_CURRENT_USER\\Software\\Microsoft\\Windows\\CurrentVersion\\Internet Settings
                    ProxyEnable    REG_DWORD    0x1
                    ProxyServer    REG_SZ    127.0.0.1:7890
                    ProxyOverride    REG_SZ    localhost;127.*;192.168.*;<local>
                    AutoConfigURL    REG_SZ    http://127.0.0.1:7890/pac.js
                """;
        var parsed = SystemProxySelector.parseWindowsRegQueryOutput(regOutput);
        assertTrue(parsed.enabled());
        assertEquals("127.0.0.1:7890", parsed.httpProxy());
        assertEquals("127.0.0.1:7890", parsed.httpsProxy());
        assertEquals("http://127.0.0.1:7890/pac.js", parsed.pacUrl());
        assertTrue(parsed.bypassRules().contains("192.168.*"));
        assertTrue(parsed.bypassRules().contains("<local>"));

        String disabledReg = """
                HKEY_CURRENT_USER\\Software\\Microsoft\\Windows\\CurrentVersion\\Internet Settings
                    ProxyEnable    REG_DWORD    0x0
                    ProxyServer    REG_SZ    127.0.0.1:7890
                """;
        var parsedDisabled = SystemProxySelector.parseWindowsRegQueryOutput(disabledReg);
        assertFalse(parsedDisabled.enabled());
    }

    @Test
    void parsesMacScutilOutput() {
        String scutil = """
                <dictionary> {
                  ExceptionsList : <array> {
                    0 : *.local
                    1 : 169.254/16
                  }
                  HTTPEnable : 1
                  HTTPPort : 7890
                  HTTPProxy : 127.0.0.1
                  HTTPSEnable : 1
                  HTTPSPort : 7891
                  HTTPSProxy : 127.0.0.1
                }
                """;
        var parsed = SystemProxySelector.parseMacScutilOutput(scutil);
        assertTrue(parsed.enabled());
        assertEquals("127.0.0.1:7890", parsed.httpProxy());
        assertEquals("127.0.0.1:7891", parsed.httpsProxy());
        assertEquals(List.of("*.local", "169.254/16"), parsed.bypassRules());
    }

    @Test
    void resolvesEnvironmentVariablesAndNoProxyWithPrecedence() {
        var osSnapshot = SystemProxySelector.parseWindowsProxySettings(1, "127.0.0.1:9999", "", null);

        var envHttps = Map.of(
                "HTTPS_PROXY", "http://127.0.0.1:8888",
                "http_proxy", "http://127.0.0.1:8887",
                "NO_PROXY", "direct.example.com,.local"
        );
        var sel = selectorWith(directDelegate(), envHttps, osSnapshot);
        assertEquals("HTTP 127.0.0.1:8888", sel.describeRoute(URI.create("https://api.openai.com/v1/models")));
        assertEquals("HTTP 127.0.0.1:8887", sel.describeRoute(URI.create("http://api.openai.com/v1/models")));
        assertEquals("DIRECT", sel.describeRoute(URI.create("https://direct.example.com/v1/models")));

        // SOCKS env proxy is ignored and falls through to OS HTTP proxy
        var socksEnv = Map.of("HTTPS_PROXY", "socks5://127.0.0.1:1080");
        var selFallback = selectorWith(directDelegate(), socksEnv, osSnapshot);
        assertEquals("HTTP 127.0.0.1:9999", selFallback.describeRoute(URI.create("https://api.openai.com/v1/models")));
    }

    @Test
    void delegateHttpProxyWinsWhileDirectOrSocksFallsThrough() {
        var osSnapshot = SystemProxySelector.parseWindowsProxySettings(1, "127.0.0.1:7890", "", null);
        Proxy delegateHttp = new Proxy(Proxy.Type.HTTP, new InetSocketAddress("127.0.0.1", 6666));
        Proxy delegateSocks = new Proxy(Proxy.Type.SOCKS, new InetSocketAddress("127.0.0.1", 1080));

        assertEquals("HTTP 127.0.0.1:6666",
                selectorWith(fixedDelegate(List.of(delegateHttp)), Map.of(), osSnapshot)
                        .describeRoute(URI.create("https://api.openai.com/v1/models")));
        assertEquals("HTTP 127.0.0.1:7890",
                selectorWith(fixedDelegate(List.of(Proxy.NO_PROXY)), Map.of(), osSnapshot)
                        .describeRoute(URI.create("https://api.openai.com/v1/models")));
        assertEquals("HTTP 127.0.0.1:7890",
                selectorWith(fixedDelegate(List.of(delegateSocks)), Map.of(), osSnapshot)
                        .describeRoute(URI.create("https://api.openai.com/v1/models")));
    }

    @Test
    void refreshesSnapshotAfterTtlAndImmediatelyAfterConnectFailed() {
        AtomicLong clock = new AtomicLong(10_000L);
        AtomicInteger reads = new AtomicInteger();
        AtomicReference<SystemProxySelector.SystemProxySnapshot> current = new AtomicReference<>(
                SystemProxySelector.parseWindowsProxySettings(1, "127.0.0.1:7890", "", null)
        );
        var sel = new SystemProxySelector(
                SystemProxySelectorTest::directDelegate,
                k -> null,
                () -> {
                    reads.incrementAndGet();
                    return current.get();
                },
                clock::get,
                3_000L
        );

        URI api = URI.create("https://api.openai.com/v1/models");
        assertEquals("HTTP 127.0.0.1:7890", sel.describeRoute(api));
        assertEquals(1, reads.get());

        // Within TTL, cached snapshot is reused
        clock.addAndGet(1_000L);
        assertEquals("HTTP 127.0.0.1:7890", sel.describeRoute(api));
        assertEquals(1, reads.get());

        // After user disables proxy and TTL expires, route switches to DIRECT
        current.set(SystemProxySelector.parseWindowsProxySettings(0, "127.0.0.1:7890", "", null));
        clock.addAndGet(3_000L);
        assertEquals("DIRECT", sel.describeRoute(api));
        assertEquals(2, reads.get());

        // User switches port and a connection failure triggers immediate invalidation (no TTL wait)
        current.set(SystemProxySelector.parseWindowsProxySettings(1, "127.0.0.1:7897", "", null));
        sel.connectFailed(api, new InetSocketAddress("127.0.0.1", 7890), new IOException("Connection refused"));
        assertEquals("HTTP 127.0.0.1:7897", sel.describeRoute(api));
        assertEquals(3, reads.get());
    }

    @Test
    void httpClientUsesSystemProxySelectorEndToEnd() throws Exception {
        AtomicReference<String> receivedRequestLine = new AtomicReference<>();
        try (ServerSocket proxySocket = new ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))) {
            int proxyPort = proxySocket.getLocalPort();
            Thread serverThread = new Thread(() -> {
                try (Socket client = proxySocket.accept();
                     BufferedReader reader = new BufferedReader(new InputStreamReader(client.getInputStream(), StandardCharsets.UTF_8));
                     OutputStream out = client.getOutputStream()) {
                    String line = reader.readLine();
                    receivedRequestLine.set(line);
                    while (line != null && !line.isEmpty()) {
                        line = reader.readLine();
                    }
                    String body = "{\"data\":[{\"id\":\"ok\"}]}";
                    String response = "HTTP/1.1 200 OK\r\n"
                            + "Content-Type: application/json\r\n"
                            + "Content-Length: " + body.getBytes(StandardCharsets.UTF_8).length + "\r\n"
                            + "Connection: close\r\n\r\n"
                            + body;
                    out.write(response.getBytes(StandardCharsets.UTF_8));
                    out.flush();
                } catch (IOException ignored) {
                }
            }, "test-http-proxy");
            serverThread.setDaemon(true);
            serverThread.start();

            var snapshot = SystemProxySelector.parseWindowsProxySettings(1, "127.0.0.1:" + proxyPort, "", null);
            var selector = selectorWith(directDelegate(), Map.of(), snapshot);
            HttpClient client = HttpClient.newBuilder()
                    .connectTimeout(Duration.ofSeconds(5))
                    .proxy(selector)
                    .build();

            HttpRequest request = HttpRequest.newBuilder(URI.create("http://smartbuilder-proxy-e2e.invalid/v1/models"))
                    .timeout(Duration.ofSeconds(5))
                    .GET()
                    .build();
            HttpResponse<String> response = client.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));

            assertEquals(200, response.statusCode());
            assertTrue(response.body().contains("\"ok\""), response.body());
            assertEquals("GET http://smartbuilder-proxy-e2e.invalid/v1/models HTTP/1.1", receivedRequestLine.get());
        }
    }

    @Test
    @EnabledOnOs(OS.WINDOWS)
    void windowsLiveRegistryReaderDoesNotThrow() {
        var snapshot = SystemProxySelector.readWindowsSystemProxy();
        assertNotNull(snapshot);
        assertNotNull(snapshot.bypassRules());
    }
}
