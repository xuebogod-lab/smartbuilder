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

    @Test
    void supportsAgentNativeV2AuditSiteMapLayerControlAndAnchorCloseups(@TempDir Path work) throws Exception {
        SelectionBox box = new SelectionBox(new BlockPos(0, 64, 0), new BlockPos(19, 79, 19));
        TerrainSnapshot terrain = TerrainSnapshot.synthetic(20, 16, 20, (x, z) -> 1);
        var site = new MasterProjectArchive.Site("save:mcp-v2-test", "minecraft:overworld", box, box, true);
        var archive = new MasterProjectArchive(work.resolve("projects"), site);
        String projectId = MasterProjectArchive.newProjectId();

        // Tiny valid 1x1 PNG base64 for mock Ponder captures
        java.awt.image.BufferedImage tinyImg = new java.awt.image.BufferedImage(4, 4, java.awt.image.BufferedImage.TYPE_INT_RGB);
        java.io.ByteArrayOutputStream pngOut = new java.io.ByteArrayOutputStream();
        javax.imageio.ImageIO.write(tinyImg, "png", pngOut);
        String tinyPngB64 = Base64.getEncoder().encodeToString(pngOut.toByteArray());

        java.util.List<com.smartbuilder.ai.master.ReviewView> capturedViews = new java.util.ArrayList<>();
        PonderCaptureCoordinator.CaptureGateway mockCam = new PonderCaptureCoordinator.CaptureGateway() {
            @Override
            public CompletableFuture<PonderCaptureCoordinator.CaptureResult> capture(
                    String taskId, String moduleId, int candidateVersion,
                    PonderCaptureCoordinator.CameraPreset preset, SelectionBox worldFocusBox,
                    BlockPos worldTargetAnchor, String anchorFacing,
                    boolean includeSurroundingTerrain, java.util.Map<BlockPos, net.minecraft.world.level.block.state.BlockState> previewInnerBlocks
            ) {
                return CompletableFuture.completedFuture(new PonderCaptureCoordinator.CaptureResult(
                        moduleId, candidateVersion, preset, 45f, 28f, 1f, tinyPngB64, null));
            }

            @Override
            public CompletableFuture<PonderCaptureCoordinator.CaptureResult> captureView(
                    String taskId, String moduleId, int candidateVersion,
                    PonderCaptureCoordinator.CameraPreset preset, SelectionBox b,
                    BlockPos anchor, String facing, boolean includeTerrain,
                    java.util.Map<BlockPos, net.minecraft.world.level.block.state.BlockState> blocks,
                    Float yaw, Float pitch, Float zoom, com.smartbuilder.ai.master.ReviewView view
            ) {
                capturedViews.add(view);
                return CompletableFuture.completedFuture(new PonderCaptureCoordinator.CaptureResult(
                        moduleId, candidateVersion, preset, 45f, 28f, 1f, tinyPngB64, null));
            }
        };

        var orch = new MasterArchitectOrchestrator(
                box, terrain,
                (msgs, text, img, cb) -> CompletableFuture.failedFuture(new AssertionError("No LLM API")),
                mockCam,
                new MasterArchitectOrchestrator.Options(
                        new AgentBudgetTracker.Config(100, 1_000_000, 60_000L),
                        ModpackBlockMatcher.Scope.ALL_VANILLA,
                        true,
                        1000L,
                        null,
                        work.resolve("work")
                ),
                null, archive, null, projectId
        );
        orch.initializeInteractiveSession("Test MCP v2 features", null);

        LocalMcpSessionBridge bridge = new LocalMcpSessionBridge() {
            @Override public boolean hasActiveSession() { return true; }
            @Override public JsonObject getStatusJson() { return new JsonObject(); }
            @Override public String getGuideText() { return orch.mcpGuide(); }
            @Override public MasterArchitectOrchestrator.ToolStepResult executeTool(JsonObject action) {
                return LocalMcpSessionBridge.fromOrchestrator(orch, action, null);
            }
        };

        LocalMcpServer server = new LocalMcpServer(0, "", bridge);
        try {
            String url = "http://127.0.0.1:" + server.getBoundPort() + "/mcp";

            // 1. Build a house with a south doorway anchor and JsonNull optional fields (exact:null, focus:null)
            JsonObject houseArgs = JsonParser.parseString("""
                    {
                      "action": "build",
                      "step": {"id": "house", "purpose": "test house"},
                      "script": "box(5,1,5,9,1,9,'floor'); box(5,2,5,9,4,9,'wall'); clear(6,2,6,8,3,8); clear(7,2,9,7,3,9); setAnchor('house_door', 7, 2, 10, 'door', 'south');",
                      "exact": {"floor": "minecraft:stone_bricks", "wall": "minecraft:oak_planks"},
                      "focus": null
                    }
                    """).getAsJsonObject();
            JsonObject houseRes = callTool(url, 1, "smartbuilder_build", houseArgs);
            assertFalse(houseRes.get("isError").getAsBoolean(), houseRes.toString());
            String houseText = houseRes.getAsJsonArray("content").get(0).getAsJsonObject().get("text").getAsString();
            assertTrue(houseText.contains("Overlap check: clean"), houseText);
            // capture defaults to false in MCP mode
            assertEquals(1, houseRes.getAsJsonArray("content").size());
            // Note: floor at (7,1,10) is not placed, only inside 5..9 -> terrain has ground at Y=1 so footing is OK
            assertTrue(houseText.contains("Anchor check: 1/1 clear"), houseText);

            // 2. Dry-run a wall script that blocks house_door and verifies Rhino ownership APIs
            int versionBeforeDry = orch.sceneVersion();
            JsonObject dryArgs = JsonParser.parseString("""
                    {
                      "action": "build",
                      "dry_run": true,
                      "step": {"id": "blocker", "purpose": "dry run blocker"},
                      "script": "var steps = listSteps(); var b = stepBounds('house'); var a = acceptedAt(7, 1, 7); var st = acceptedStepAt(7, 1, 7); var ancs = listAnchors(); if (steps.indexOf('house') < 0 || !b || b.minX !== 5 || !a || a.stepId !== 'house' || st !== 'house' || ancs.length < 1) { throw new Error('ownership API failed'); } set(7, 2, 9, 'brick'); clear(7, 1, 9, 7, 1, 9); set(7, 2, 10, 'brick');",
                      "exact": {"brick": "minecraft:cobblestone"}
                    }
                    """).getAsJsonObject();
            JsonObject dryRes = callTool(url, 2, "smartbuilder_build", dryArgs);
            assertFalse(dryRes.get("isError").getAsBoolean(), dryRes.toString());
            String dryText = dryRes.getAsJsonArray("content").get(0).getAsJsonObject().get("text").getAsString();
            assertTrue(dryText.contains("[DRY RUN"), dryText);
            assertTrue(dryText.contains("Overlap check: overwrote house (1 blocks, 1 carved"), dryText);
            assertTrue(dryText.contains("BLOCKED_FRONT"), dryText);
            assertEquals(versionBeforeDry, orch.sceneVersion());
            assertFalse(orch.acceptedSteps().contains("blocker"));

            // 3. Commit blocker WITH real doorway block so anchor_closeups prioritizes it, plus floating anchor check
            JsonObject blockerArgs = JsonParser.parseString("""
                    {
                      "action": "build",
                      "step": {"id": "blocker", "purpose": "blocks door and adds floating anchor"},
                      "script": "set(7, 2, 10, 'brick'); set(2, 6, 2, 'brick'); setAnchor('floating_walk', 2, 6, 2, 'walkway', 'east'); clear(2, 5, 2, 2, 4, 2);",
                      "exact": {"brick": "minecraft:cobblestone"}
                    }
                    """).getAsJsonObject();
            JsonObject blockerRes = callTool(url, 3, "smartbuilder_build", blockerArgs);
            assertFalse(blockerRes.get("isError").getAsBoolean(), blockerRes.toString());
            String blockerText = blockerRes.getAsJsonArray("content").get(0).getAsJsonObject().get("text").getAsString();
            assertTrue(blockerText.contains("BLOCKED_FRONT"), blockerText);

            // 4. Add a floating step directly to test FLOATING_DROP
            JsonObject floatArgs = JsonParser.parseString("""
                    {
                      "action": "build",
                      "step": {"id": "skywalk", "purpose": "floating walkway"},
                      "script": "set(15, 8, 15, 'slab_m'); setAnchor('sky_entry', 15, 10, 15, 'walkway', 'north');",
                      "exact": {"slab_m": "minecraft:cobblestone"}
                    }
                    """).getAsJsonObject();
            JsonObject floatRes = callTool(url, 4, "smartbuilder_build", floatArgs);
            assertFalse(floatRes.get("isError").getAsBoolean(), floatRes.toString());
            String floatText = floatRes.getAsJsonArray("content").get(0).getAsJsonObject().get("text").getAsString();
            assertTrue(floatText.contains("FLOATING_DROP"), floatText);

            // 5. smartbuilder_query: site_map + audit inside batch
            JsonObject batchArgs = JsonParser.parseString("""
                    {"action":"batch","queries":[{"action":"site_map"},{"action":"audit"}]}
                    """).getAsJsonObject();
            JsonObject batchRes = callTool(url, 5, "smartbuilder_query", batchArgs);
            assertFalse(batchRes.get("isError").getAsBoolean(), batchRes.toString());
            String batchText = batchRes.getAsJsonArray("content").get(0).getAsJsonObject().get("text").getAsString();
            assertTrue(batchText.contains("SITE MAP"), batchText);
            assertTrue(batchText.contains("[FEATURE MAP]"), batchText);
            assertTrue(batchText.contains("SCENE AUDIT"), batchText);
            assertTrue(batchText.contains("BLOCKED_FRONT"), batchText);

            // 6. smartbuilder_view: anchor_closeups synthesizes eye-level perspective cameras targeting flagged anchors
            JsonObject closeupArgs = JsonParser.parseString("{\"mode\":\"anchor_closeups\",\"refresh\":true}").getAsJsonObject();
            JsonObject closeupRes = callTool(url, 6, "smartbuilder_view", closeupArgs);
            assertFalse(closeupRes.get("isError").getAsBoolean(), closeupRes.toString());
            String closeupText = closeupRes.getAsJsonArray("content").get(0).getAsJsonObject().get("text").getAsString();
            assertTrue(closeupText.contains("Anchor 1: house_door"), closeupText);
            assertTrue(closeupText.contains("Saved image:"), closeupText);
            assertFalse(capturedViews.isEmpty());
            assertNotNull(capturedViews.get(0).eye());
            assertEquals(2, closeupRes.getAsJsonArray("content").size());

            // 7. smartbuilder_view with inline_image:false returns disk path without base64 image block
            JsonObject diskOnlyArgs = JsonParser.parseString("{\"mode\":\"projection\",\"faces\":[\"top\"],\"inline_image\":false}").getAsJsonObject();
            JsonObject diskOnlyRes = callTool(url, 7, "smartbuilder_view", diskOnlyArgs);
            assertFalse(diskOnlyRes.get("isError").getAsBoolean(), diskOnlyRes.toString());
            assertEquals(1, diskOnlyRes.getAsJsonArray("content").size());
            assertTrue(diskOnlyRes.getAsJsonArray("content").get(0).getAsJsonObject().get("text").getAsString().contains("Saved image:"));

            // 8. insert_before places ground layer UNDER house so house material wins at overlap!
            JsonObject groundArgs = JsonParser.parseString("""
                    {
                      "action": "build",
                      "insert_before": "house",
                      "step": {"id": "ground_pad", "purpose": "stone pad beneath house"},
                      "script": "box(5,1,5,9,1,9,'pad');",
                      "exact": {"pad": "minecraft:dirt"}
                    }
                    """).getAsJsonObject();
            JsonObject groundRes = callTool(url, 8, "smartbuilder_build", groundArgs);
            assertFalse(groundRes.get("isError").getAsBoolean(), groundRes.toString());
            assertEquals("ground_pad", orch.acceptedSteps().get(0));
            assertEquals("house", orch.acceptedSteps().get(1));
            // Composite block at (7,1,7) should be stone_bricks from house (higher layer), NOT dirt from ground_pad!
            var centerBlock = orch.store().compositeCompiledBlocks(false).get(new BlockPos(7, 1, 7));
            assertEquals(net.minecraft.world.level.block.Blocks.STONE_BRICKS, centerBlock.getBlock());

            // 9. reorder_steps flips precedence so ground_pad overrides house
            JsonObject reorderArgs = JsonParser.parseString("""
                    {"action":"reorder_steps","order":["house","ground_pad","blocker","skywalk"]}
                    """).getAsJsonObject();
            JsonObject reorderRes = callTool(url, 9, "smartbuilder_build", reorderArgs);
            assertFalse(reorderRes.get("isError").getAsBoolean(), reorderRes.toString());
            assertEquals("house", orch.acceptedSteps().get(0));
            assertEquals("ground_pad", orch.acceptedSteps().get(1));
            assertEquals(net.minecraft.world.level.block.Blocks.DIRT,
                    orch.store().compositeCompiledBlocks(false).get(new BlockPos(7, 1, 7)).getBlock());

            // 10. remove_step deletes blocker and skywalk cleanly (and their anchors!)
            JsonObject rm1 = callTool(url, 10, "smartbuilder_build",
                    JsonParser.parseString("{\"action\":\"remove_step\",\"step_id\":\"blocker\"}").getAsJsonObject());
            assertFalse(rm1.get("isError").getAsBoolean(), rm1.toString());
            assertFalse(orch.acceptedSteps().contains("blocker"));
            assertFalse(orch.store().getAcceptedAnchorsSnapshot().containsKey("floating_walk"));
            assertFalse(orch.store().compositeCompiledBlocks(false).containsKey(new BlockPos(7, 2, 10)));

            // 11. Archive persists final layer order cleanly
            JsonObject finishRes = callTool(url, 11, "smartbuilder_finish",
                    JsonParser.parseString("{\"summary\":\"v2 tested\"}").getAsJsonObject());
            assertFalse(finishRes.get("isError").getAsBoolean(), finishRes.toString());
            var reloaded = archive.load();
            assertNotNull(reloaded);
            assertEquals(java.util.List.of("house", "ground_pad", "skywalk"),
                    new java.util.ArrayList<>(reloaded.layers().keySet()));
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
