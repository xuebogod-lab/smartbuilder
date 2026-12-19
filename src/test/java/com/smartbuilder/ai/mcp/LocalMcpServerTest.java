package com.smartbuilder.ai.mcp;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.smartbuilder.ai.ModpackBlockMatcher;
import com.smartbuilder.ai.master.AgentBudgetTracker;
import com.smartbuilder.ai.master.MasterArchitectOrchestrator;
import com.smartbuilder.ai.master.MasterProjectArchive;
import com.smartbuilder.ai.master.PonderCaptureCoordinator;
import com.smartbuilder.ai.master.TerrainSnapshot;
import com.smartbuilder.data.SelectionBox;
import net.minecraft.core.BlockPos;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Base64;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class LocalMcpServerTest {

    private static final HttpClient CLIENT = HttpClient.newBuilder()
            .version(HttpClient.Version.HTTP_1_1)
            .proxy(java.net.ProxySelector.of(null))
            .build();

    @Test
    void enforcesLoopbackSecurityAndBearerAuth() throws Exception {
        LocalMcpSessionBridge stub = new LocalMcpSessionBridge() {
            @Override public boolean hasActiveSession() { return false; }
            @Override public JsonObject getStatusJson() { return new JsonObject(); }
            @Override public String getGuideText() { return "guide"; }
            @Override public MasterArchitectOrchestrator.ToolStepResult executeTool(JsonObject action) {
                throw new UnsupportedOperationException();
            }
        };
        LocalMcpServer server = new LocalMcpServer(0, "secret-token", stub);
        try {
            int port = server.getBoundPort();
            String url = "http://127.0.0.1:" + port + "/mcp";
            String health = "http://127.0.0.1:" + port + "/health";

            // Non-loopback Origin rejected with 403
            HttpResponse<String> badOrigin = CLIENT.send(
                    HttpRequest.newBuilder(URI.create(health))
                            .header("Origin", "https://evil.example.com")
                            .GET().build(),
                    HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            assertEquals(403, badOrigin.statusCode());

            // Missing/wrong Bearer token rejected with 401
            HttpResponse<String> noAuth = CLIENT.send(
                    HttpRequest.newBuilder(URI.create(health)).GET().build(),
                    HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            assertEquals(401, noAuth.statusCode());

            // Valid token succeeds
            HttpResponse<String> okHealth = CLIENT.send(
                    HttpRequest.newBuilder(URI.create(health))
                            .header("Authorization", "Bearer secret-token")
                            .GET().build(),
                    HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            assertEquals(200, okHealth.statusCode());
            assertTrue(okHealth.body().contains("\"ok\": true"));

            // Non-loopback Host header rejected with 403 directly over raw TCP socket
            assertFalse(LocalMcpServer.isLoopbackHost("evil.example.com:25585"));
            assertTrue(LocalMcpServer.isLoopbackHost("127.0.0.1:25585"));
            assertTrue(LocalMcpServer.isLoopbackHost("localhost"));
            assertTrue(LocalMcpServer.isLoopbackHost("[::1]:25585"));
            assertFalse(LocalMcpServer.isLoopbackOrigin("https://evil.example.com"));
            assertTrue(LocalMcpServer.isLoopbackOrigin("http://127.0.0.1:3000"));

            // Wrong auth on POST /mcp returns 401
            HttpResponse<String> badMcp = CLIENT.send(
                    HttpRequest.newBuilder(URI.create(url))
                            .header("Content-Type", "application/json")
                            .header("Authorization", "Bearer wrong")
                            .POST(HttpRequest.BodyPublishers.ofString("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"ping\"}"))
                            .build(),
                    HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            assertEquals(401, badMcp.statusCode());
        } finally {
            server.close();
        }
    }

    @Test
    void executesFullInteractiveBuildWorkflowOverMcpHttp(@TempDir Path work) throws Exception {
        SelectionBox box = new SelectionBox(new BlockPos(0, 64, 0), new BlockPos(15, 79, 15));
        TerrainSnapshot terrain = TerrainSnapshot.synthetic(16, 16, 16, (x, z) -> 1);
        var site = new MasterProjectArchive.Site("save:mcp-test", "minecraft:overworld", box, box, true);
        var archive = new MasterProjectArchive(work.resolve("projects"), site);
        String projectId = MasterProjectArchive.newProjectId();
        AtomicInteger previewPublishes = new AtomicInteger();
        AtomicBoolean finishedCallback = new AtomicBoolean();

        PonderCaptureCoordinator.CaptureGateway mockCam = new PonderCaptureCoordinator.CaptureGateway() {
            @Override
            public CompletableFuture<PonderCaptureCoordinator.CaptureResult> capture(
                    String taskId, String moduleId, int candidateVersion,
                    PonderCaptureCoordinator.CameraPreset preset, SelectionBox worldFocusBox,
                    BlockPos worldTargetAnchor, String anchorFacing,
                    boolean includeSurroundingTerrain, java.util.Map<BlockPos, net.minecraft.world.level.block.state.BlockState> previewInnerBlocks
            ) {
                return CompletableFuture.completedFuture(new PonderCaptureCoordinator.CaptureResult(
                        moduleId, candidateVersion, preset, 45f, 28f, 1f, null, "headless"));
            }

            @Override
            public void publishLivePreview(
                    String statusLabel,
                    java.util.Map<BlockPos, net.minecraft.world.level.block.state.BlockState> compositeCompiledBlocks,
                    com.smartbuilder.ai.VoxelScriptEngine.ScriptResult compositeVoxels,
                    java.util.Map<String, com.smartbuilder.ai.BlueprintDslCompiler.PaletteEntry> palette
            ) {
                previewPublishes.incrementAndGet();
            }
        };

        var orch = new MasterArchitectOrchestrator(
                box,
                terrain,
                (msgs, text, img, cb) -> CompletableFuture.failedFuture(new AssertionError("Should never call LLM API")),
                mockCam,
                new MasterArchitectOrchestrator.Options(
                        new AgentBudgetTracker.Config(100, 1_000_000, 60_000L),
                        ModpackBlockMatcher.Scope.ALL_VANILLA,
                        false,
                        1000L,
                        null,
                        work.resolve("work")
                ),
                null,
                archive,
                null,
                projectId
        );
        orch.initializeInteractiveSession("Build a stone plinth with a helper library", null);

        LocalMcpSessionBridge bridge = new LocalMcpSessionBridge() {
            @Override public boolean hasActiveSession() { return true; }
            @Override public JsonObject getStatusJson() {
                JsonObject s = new JsonObject();
                s.addProperty("active", true);
                s.addProperty("sizeX", box.sizeX());
                s.addProperty("pendingRequest", orch.currentRequest());
                return s;
            }
            @Override public String getGuideText() {
                return orch.interactiveGuide() + "\n" + orch.interactiveSiteSummary();
            }
            @Override public MasterArchitectOrchestrator.ToolStepResult executeTool(JsonObject action) {
                return LocalMcpSessionBridge.fromOrchestrator(orch, action, () -> finishedCallback.set(true));
            }
        };

        LocalMcpServer server = new LocalMcpServer(0, "", bridge);
        try {
            String url = "http://127.0.0.1:" + server.getBoundPort() + "/mcp";

            // 1. initialize
            HttpResponse<String> initResp = postMcp(url, "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"initialize\",\"params\":{}}");
            assertEquals(200, initResp.statusCode());
            assertTrue(initResp.headers().firstValue("Mcp-Session-Id").isPresent());
            JsonObject initJson = JsonParser.parseString(initResp.body()).getAsJsonObject();
            assertEquals("2025-03-26", initJson.getAsJsonObject("result").get("protocolVersion").getAsString());

            // 2. notifications/initialized -> 202
            HttpResponse<String> notifResp = postMcp(url, "{\"jsonrpc\":\"2.0\",\"method\":\"notifications/initialized\"}");
            assertEquals(202, notifResp.statusCode());

            // 3. tools/list -> 7 smartbuilder_* tools
            JsonObject listJson = callRpc(url, 2, "tools/list", new JsonObject());
            JsonArray tools = listJson.getAsJsonObject("result").getAsJsonArray("tools");
            assertEquals(7, tools.size());

            // 4. smartbuilder_status
            JsonObject statusRes = callTool(url, 3, "smartbuilder_status", new JsonObject());
            assertFalse(statusRes.get("isError").getAsBoolean());
            String statusText = statusRes.getAsJsonArray("content").get(0).getAsJsonObject().get("text").getAsString();
            assertTrue(statusText.contains("Build a stone plinth"));

            // 5. smartbuilder_get_guide
            JsonObject guideRes = callTool(url, 4, "smartbuilder_get_guide", new JsonObject());
            assertFalse(guideRes.get("isError").getAsBoolean());
            String guideText = guideRes.getAsJsonArray("content").get(0).getAsJsonObject().get("text").getAsString();
            assertTrue(guideText.contains("RHINO VOXEL"));

            // 6. smartbuilder_query (terrain)
            JsonObject tArgs = JsonParser.parseString("{\"action\":\"terrain\",\"min_x\":2,\"max_x\":10,\"min_z\":2,\"max_z\":10}").getAsJsonObject();
            JsonObject terrainRes = callTool(url, 5, "smartbuilder_query", tArgs);
            assertFalse(terrainRes.get("isError").getAsBoolean());
            assertTrue(terrainRes.getAsJsonArray("content").get(0).getAsJsonObject().get("text").getAsString().contains("ground_min_y"));

            // 7. smartbuilder_write_library
            JsonObject libArgs = JsonParser.parseString(
                    "{\"name\":\"plinth\",\"script\":\"function makePlinth(x,z){box(x,2,z,x+2,2,z+2,'base');}\"}").getAsJsonObject();
            JsonObject libRes = callTool(url, 6, "smartbuilder_write_library", libArgs);
            assertFalse(libRes.get("isError").getAsBoolean());

            // 8. smartbuilder_build using the library
            JsonObject buildArgs = JsonParser.parseString("""
                    {
                      "action": "build",
                      "step": {"id": "base", "purpose": "plinth"},
                      "use": ["plinth"],
                      "script": "makePlinth(4, 4);",
                      "palette": {"base": {"color": "#707478", "texture": "stone"}},
                      "capture": false
                    }
                    """).getAsJsonObject();
            JsonObject buildRes = callTool(url, 7, "smartbuilder_build", buildArgs);
            assertFalse(buildRes.get("isError").getAsBoolean(), buildRes.toString());
            assertTrue(previewPublishes.get() >= 1);
            assertEquals(9, orch.store().compositeCompiledBlocks(false).size());

            // 9. smartbuilder_view (projection -> returns native MCP image block!)
            JsonObject viewArgs = JsonParser.parseString("{\"mode\":\"projection\",\"faces\":[\"south\",\"top\"]}").getAsJsonObject();
            JsonObject viewRes = callTool(url, 8, "smartbuilder_view", viewArgs);
            assertFalse(viewRes.get("isError").getAsBoolean(), viewRes.toString());
            JsonArray viewContent = viewRes.getAsJsonArray("content");
            assertEquals(2, viewContent.size(), "Projection should return text + image");
            JsonObject imgBlock = viewContent.get(1).getAsJsonObject();
            assertEquals("image", imgBlock.get("type").getAsString());
            assertEquals("image/png", imgBlock.get("mimeType").getAsString());
            byte[] pngBytes = Base64.getDecoder().decode(imgBlock.get("data").getAsString());
            assertTrue(pngBytes.length > 8 && pngBytes[0] == (byte) 0x89 && pngBytes[1] == 'P');

            // 10. smartbuilder_finish
            JsonObject finishArgs = JsonParser.parseString("{\"summary\":\"Stone plinth done\"}").getAsJsonObject();
            JsonObject finishRes = callTool(url, 9, "smartbuilder_finish", finishArgs);
            assertFalse(finishRes.get("isError").getAsBoolean(), finishRes.toString());
            assertTrue(finishedCallback.get());
            assertNotNull(archive.load());
        } finally {
            server.close();
        }
    }

    private static HttpResponse<String> postMcp(String url, String body) throws Exception {
        return CLIENT.send(
                HttpRequest.newBuilder(URI.create(url))
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8))
                        .build(),
                HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    private static JsonObject callRpc(String url, int id, String method, JsonObject params) throws Exception {
        JsonObject req = new JsonObject();
        req.addProperty("jsonrpc", "2.0");
        req.addProperty("id", id);
        req.addProperty("method", method);
        req.add("params", params);
        HttpResponse<String> resp = postMcp(url, req.toString());
        assertEquals(200, resp.statusCode());
        return JsonParser.parseString(resp.body()).getAsJsonObject();
    }

    private static JsonObject callTool(String url, int id, String name, JsonObject args) throws Exception {
        JsonObject params = new JsonObject();
        params.addProperty("name", name);
        params.add("arguments", args);
        return callRpc(url, id, "tools/call", params).getAsJsonObject("result");
    }
}
