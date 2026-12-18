package com.smartbuilder.ai.master;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.smartbuilder.ai.BlueprintDslCompiler;
import com.smartbuilder.ai.BlockSurfaceColorIndex;
import com.smartbuilder.ai.ModpackBlockMatcher;
import com.smartbuilder.ai.OpenAiArchitectClient;
import com.smartbuilder.ai.VoxelScriptEngine;
import com.smartbuilder.data.SelectionBox;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Automated verification suite for the tool-driven SmartBuilder Master Architect Agent:
 * 1. Anchor propagation & layer retraction across Rhino executions
 * 2. Material family coherence, scope selection & surface color cache reload invalidation
 * 3. Connection/rate-limit/empty-reply retries, global budget cutoff, and capture timeout resilience
 * 4. Direct Rhino script editing, paged read_script, Ponder camera steering & shared-site connections.
 */
class MasterArchitectAgentTest {

    @BeforeAll
    static void bootstrapMinecraftRegistries() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    private static OpenAiArchitectClient.LlmCallResult reply(String content) {
        return new OpenAiArchitectClient.LlmCallResult(content, 100, 50, true, 5);
    }

    // ==================== 1. Anchor Propagation & Layer Retraction ====================

    @Test
    void measuredAnchorDriftPropagatesToDownstreamRoadAndLayerRetractionRemovesOldEaves() {
        SelectionBox box = new SelectionBox(BlockPos.ZERO, new BlockPos(31, 31, 31));
        TerrainSnapshot flat = TerrainSnapshot.synthetic(32, 32, 32, (x, z) -> 1);
        LayeredVoxelStore store = new LayeredVoxelStore(flat);

        // 1. Terrace declares its realized footY=4 via setAnchor(...)
        MasterPlan.ModuleBounds terraceBounds = new MasterPlan.ModuleBounds(8, 0, 8, 22, 16, 20);
        MasterPlan.ModuleSpec terraceMod = new MasterPlan.ModuleSpec(
                "terrace", "Terrace", "Raised pad", terraceBounds, List.of(), List.of(),
                List.of(new MasterPlan.AnchorSpec("terrace_entry", 15, 3, 20, "terrace", "south")),
                new MasterPlan.TerrainConstraint("flat_grounded", 2, 3, 3, 4, false, true),
                List.of(), "OBLIQUE_OVERVIEW");

        String terraceJsClean = """
                box(10, 2, 10, 20, 3, 19, 'foundation');
                box(10, 2, 20, 20, 2, 20, 'foundation');
                box(14, 3, 20, 16, 3, 20, 'foundation');
                setAnchor('terrace_entry', 15, 4, 20, 'terrace', 'south');
                """;
        RhinoModuleExecutor.ModuleExecResult tExec = RhinoModuleExecutor.execute(terraceJsClean, terraceMod, box, store.createReadOnlyUpstreamView("terrace"));
        assertEquals(4, tExec.declaredAnchors().get("terrace_entry").y(), "Declared anchor should override planned y=3 with actual footY=4");

        store.commitCandidate(new LayeredVoxelStore.ModuleLayer(
                "terrace", 1, terraceJsClean, tExec.voxels(), tExec.declaredAnchors(), Map.of(), Map.of(), 1L, 1L));

        // 2. Downstream road reads upstream anchor("terrace_entry").y -> MUST see actual measured y = 4!
        MasterPlan.ModuleBounds roadBounds = new MasterPlan.ModuleBounds(12, 0, 21, 18, 10, 26);
        MasterPlan.ModuleSpec roadMod = new MasterPlan.ModuleSpec(
                "road", "Approach Road", "Stairs to terrace", roadBounds, List.of("terrace"),
                List.of("terrace_entry"), List.of(new MasterPlan.AnchorSpec("road_top", 15, 3, 21, "road", "north")),
                new MasterPlan.TerrainConstraint("flat_grounded", 2, 3, 3, 4, false, true),
                List.of(), "ENTRANCE_FRONT");

        String roadJs = """
                var a = anchor('terrace_entry');
                // Build step directly to actual measured height a.y - 1 (which is 3, NOT planned 2!)
                box(14, 2, 21, 16, a.y - 1, 21, 'stair_stone');
                box(14, 2, 22, 16, 2, 23, 'path_stone');
                setAnchor('road_top', 15, a.y, 21, 'road', 'north');
                """;
        LayeredVoxelStore.LayeredSiteView roadView = store.createReadOnlyUpstreamView("road");
        RhinoModuleExecutor.ModuleExecResult rExec = RhinoModuleExecutor.execute(roadJs, roadMod, box, roadView);
        assertTrue(rExec.voxels().containsKey(new BlockPos(15, 3, 21)),
                "Downstream road must read actual measured terrace height (y=4 -> step at y=3)");

        // 3. Test layer retraction: roof v1 places eaves at z=20, v2 shortens eaves to z=19 -> z=20 MUST vanish!
        MasterPlan.ModuleBounds gateBounds = new MasterPlan.ModuleBounds(10, 2, 10, 20, 15, 21);
        MasterPlan.ModuleSpec gateMod = new MasterPlan.ModuleSpec(
                "gate", "Gate", "Gatehouse", gateBounds, List.of("terrace"), List.of(), List.of(),
                new MasterPlan.TerrainConstraint("flat_grounded", 2, 3, 3, 4, false, false),
                List.of(), "ENTRANCE_FRONT");

        String gateV1 = "box(12, 8, 18, 18, 8, 21, 'roof_main');";
        String gateV2 = "box(12, 8, 18, 18, 8, 19, 'roof_main');";
        RhinoModuleExecutor.ModuleExecResult g1 = RhinoModuleExecutor.execute(gateV1, gateMod, box, store.createReadOnlyUpstreamView("gate"));
        store.commitCandidate(new LayeredVoxelStore.ModuleLayer("gate", 1, gateV1, g1.voxels(), Map.of(), Map.of(), Map.of(), 10L, 10L));
        assertTrue(store.compositeVoxels(false).containsKey(new BlockPos(15, 8, 21)), "v1 eave should exist at z=21");

        RhinoModuleExecutor.ModuleExecResult g2 = RhinoModuleExecutor.execute(gateV2, gateMod, box, store.createReadOnlyUpstreamView("gate"));
        store.commitCandidate(new LayeredVoxelStore.ModuleLayer("gate", 2, gateV2, g2.voxels(), Map.of(), Map.of(), Map.of(), 20L, 20L));
        assertFalse(store.compositeVoxels(false).containsKey(new BlockPos(15, 8, 21)), "v2 shortened eave must cleanly retract old z=21 blocks");
        assertTrue(store.compositeVoxels(false).containsKey(new BlockPos(15, 8, 19)), "v2 eave at z=19 must remain");
    }

    // ==================== 3. Material Family Coherence & Texture Cache Reload ====================

    @Test
    void coherentFamilyMatchingUnifiesRoofStairsSlabsAndBlocksAndInvalidatesCacheOnReload() {
        assertEquals("minecraft:deepslate_brick", ModpackBlockMatcher.extractMaterialFamily(ResourceLocation.parse("minecraft:deepslate_bricks")));
        assertEquals("minecraft:deepslate_brick", ModpackBlockMatcher.extractMaterialFamily(ResourceLocation.parse("minecraft:deepslate_brick_stairs")));
        assertEquals("minecraft:deepslate_brick", ModpackBlockMatcher.extractMaterialFamily(ResourceLocation.parse("minecraft:deepslate_brick_slab")));
        assertEquals("minecraft:spruce", ModpackBlockMatcher.extractMaterialFamily(ResourceLocation.parse("minecraft:spruce_planks")));
        assertEquals("minecraft:spruce", ModpackBlockMatcher.extractMaterialFamily(ResourceLocation.parse("minecraft:spruce_stairs")));

        // Match a roof tag using BLOCK + STAIRS + SLAB -> should pick a coherent family across all 3 shapes!
        ModpackBlockMatcher.TagMaterialSelection sel = ModpackBlockMatcher.matchCoherentFamilyForTag(
                "roof_main",
                Set.of(VoxelScriptEngine.BlockShape.BLOCK, VoxelScriptEngine.BlockShape.STAIRS, VoxelScriptEngine.BlockShape.SLAB),
                "#3B3F46",
                ModpackBlockMatcher.TextureFeel.STONE,
                ModpackBlockMatcher.Scope.ALL_VANILLA,
                null,
                false
        );
        Block bBlock = sel.blocksByShape().get(VoxelScriptEngine.BlockShape.BLOCK).get(0);
        Block bStairs = sel.blocksByShape().get(VoxelScriptEngine.BlockShape.STAIRS).get(0);
        Block bSlab = sel.blocksByShape().get(VoxelScriptEngine.BlockShape.SLAB).get(0);
        assertEquals(
                ModpackBlockMatcher.extractMaterialFamily(net.minecraft.core.registries.BuiltInRegistries.BLOCK.getKey(bStairs)),
                ModpackBlockMatcher.extractMaterialFamily(net.minecraft.core.registries.BuiltInRegistries.BLOCK.getKey(bSlab)),
                "Roof stairs and slabs must come from the same coherent material family"
        );
        assertNotNull(bBlock);

        // Verify resource reload bumps cache version cleanly
        int vBefore = BlockSurfaceColorIndex.getResourceVersion();
        BlockSurfaceColorIndex.invalidateOnResourceReload();
        assertEquals(vBefore + 1, BlockSurfaceColorIndex.getResourceVersion());

        // Verify linear RGB math round-trip
        double lin = BlockSurfaceColorIndex.srgbToLinear(0.5);
        assertEquals(0.5, BlockSurfaceColorIndex.linearToSrgb(lin), 1e-5);
    }

    @Test
    void volcanicRockKeepsStoneAcrossFullBlocksAndPillars() {
        var shapes = Set.of(VoxelScriptEngine.BlockShape.BLOCK, VoxelScriptEngine.BlockShape.PILLAR);
        for (var scope : ModpackBlockMatcher.Scope.values()) {
            var selection = ModpackBlockMatcher.matchCoherentFamilyForTag("volcanic_rock", shapes, "#3E3F44",
                    ModpackBlockMatcher.TextureFeel.STONE, scope, null, true);
            for (var shape : shapes) {
                for (Block block : selection.blocksByShape().get(shape)) {
                    var id = net.minecraft.core.registries.BuiltInRegistries.BLOCK.getKey(block);
                    assertFalse(block.defaultBlockState().is(net.minecraft.tags.BlockTags.LOGS), id::toString);
                    assertFalse(block.defaultBlockState().is(net.minecraft.tags.BlockTags.PLANKS), id::toString);
                    if (scope == ModpackBlockMatcher.Scope.SURVIVAL) {
                        assertFalse(id.getPath().contains("basalt"), id::toString);
                        assertFalse(id.getPath().contains("blackstone"), id::toString);
                    }
                }
            }
        }
    }

    @Test
    void appliesNaturalAndAcquiredScopesIndependentlyAndPersistsThem() {
        var palette = BlueprintDslCompiler.parsePaintPalette(JsonParser.parseString("""
                {"volcanic_rock":{"color":"#3E3F44","texture":"stone","scope":"NATURAL","variation":true},
                 "deck":{"color":"#AA5599","texture":"wood","scope":"ACQUIRED"},
                 "railing":{"color":"#AA5599","texture":"wood","scope":"ALL_VANILLA"}}
                """).getAsJsonObject());
        assertEquals(ModpackBlockMatcher.Scope.NATURAL, palette.get("volcanic_rock").scope());
        assertEquals(ModpackBlockMatcher.Scope.NATURAL,
                new com.google.gson.Gson().fromJson(AgentWorkspace.json(palette.get("volcanic_rock")), BlueprintDslCompiler.PaletteEntry.class).scope());
        var shape = VoxelScriptEngine.BlockShape.BLOCK;
        var block = new VoxelScriptEngine.TaggedVoxel(shape, "volcanic_rock", null, null, false, false);
        var deck = new VoxelScriptEngine.TaggedVoxel(shape, "deck", null, null, false, false);
        var fence = new VoxelScriptEngine.TaggedVoxel(VoxelScriptEngine.BlockShape.FENCE, "railing", null, null, false, false);
        var compiled = BlueprintDslCompiler.renderClassifiedPalette(Map.of(BlockPos.ZERO, block,
                        new BlockPos(1, 0, 0), deck, new BlockPos(2, 0, 0), fence),
                palette, ModpackBlockMatcher.Scope.ALL_MODPACK, Set.of(net.minecraft.world.level.block.Blocks.SPRUCE_PLANKS));
        var rockChoices = compiled.selections().get("volcanic_rock").blocksByShape().get(shape);
        assertFalse(rockChoices.isEmpty());
        for (Block selected : rockChoices) {
            assertTrue(ModpackBlockMatcher.isNaturalBlock(selected));
            assertFalse(net.minecraft.core.registries.BuiltInRegistries.BLOCK.getKey(selected).getPath().contains("brick"));
        }
        assertEquals(net.minecraft.world.level.block.Blocks.SPRUCE_PLANKS, compiled.blocks().get(new BlockPos(1, 0, 0)).getBlock());
        var fenceShape = VoxelScriptEngine.BlockShape.FENCE;
        assertFalse(ModpackBlockMatcher.hasCandidates(fenceShape, ModpackBlockMatcher.Scope.NATURAL, Set.of()));
        var missing = ModpackBlockMatcher.matchCoherentFamilyForTag("fence", Set.of(fenceShape), "#AF8D60",
                ModpackBlockMatcher.TextureFeel.WOOD, ModpackBlockMatcher.Scope.ACQUIRED, false, Set.of());
        assertEquals(Set.of(fenceShape), missing.scopeFallbacks());
        assertTrue(ModpackBlockMatcher.isNaturalBlock(net.minecraft.world.level.block.Blocks.GRAVEL));
        assertTrue(ModpackBlockMatcher.isNaturalBlock(net.minecraft.world.level.block.Blocks.BLACKSTONE));
        assertFalse(ModpackBlockMatcher.isNaturalBlock(net.minecraft.world.level.block.Blocks.CRACKED_DEEPSLATE_BRICKS));
    }

    @Test
    void stopsAfterTenReconnectsWhenEveryHandshakeFails() {
        var terrain = TerrainSnapshot.synthetic(16, 16, 16, (x, z) -> 1);
        var attempts = new AtomicInteger();
        List<String> updates = new ArrayList<>();
        MasterArchitectOrchestrator.LlmGateway llm = (messages, input, image, progress) -> {
            attempts.incrementAndGet();
            return CompletableFuture.failedFuture(handshakeFailure());
        };
        var orch = new MasterArchitectOrchestrator(terrain.innerBox(), terrain, llm, null,
                new MasterArchitectOrchestrator.Options(new AgentBudgetTracker.Config(1, 100_000, 60_000L),
                        ModpackBlockMatcher.Scope.ALL_VANILLA, false, 500L, null), updates::add);
        var result = orch.run("Build a terrace", null);
        assertEquals(11, attempts.get(), "Initial connect plus ten reconnects");
        assertEquals(1, orch.budget().getApiCallsUsed(), "Only the terminal failure uses a model call record");
        assertEquals(0, orch.budget().getTotalTokensUsed());
        assertTrue(updates.stream().anyMatch(update -> update.contains("10/10")));
        assertTrue(result.summary().contains("已尝试重连 10 次"), result.summary());
    }

    @Test
    void rateLimitResumesSameDecisionWithoutRebuilding(@TempDir Path workspace) {
        var terrain = TerrainSnapshot.synthetic(32, 16, 32, (x, z) -> 1);
        var attempts = new AtomicInteger();
        var updates = new ArrayList<String>();
        var prompts = new ArrayList<String>();
        var captures = new AtomicInteger();
        MasterArchitectOrchestrator.LlmGateway model = (messages, input, image, callback) -> {
            int call = attempts.incrementAndGet();
            if (call == 1) {
                assertEquals("player-image", image);
                return CompletableFuture.completedFuture(reply(AgentWorkspace.json(Map.of("action", "build",
                        "step", Map.of("id", "windmill"), "script", "box(8,2,8,12,2,12,'foundation');",
                        "palette", Map.of("foundation", Map.of("color", "#707478", "texture", "stone"))))));
            }
            if (call <= 4) {
                prompts.add(input);
                assertEquals("cached-shot", image);
            }
            if (call == 2 || call == 3) return CompletableFuture.failedFuture(
                    new OpenAiArchitectClient.HttpFailure(call == 2 ? 429 : 502, "1", "temporary"));
            if (call > 5) throw new AssertionError(input);
            return CompletableFuture.completedFuture(reply("{\"action\":\"finish\"}"));
        };
        var orch = new MasterArchitectOrchestrator(terrain.innerBox(), terrain, model,
                (task, id, ver, preset, focus, anchor, facing, surroundings, blocks) -> {
                    captures.incrementAndGet();
                    return CompletableFuture.completedFuture(new PonderCaptureCoordinator.CaptureResult(
                            id, ver, preset, 45, 28, 1, "cached-shot", null));
                }, new MasterArchitectOrchestrator.Options(new AgentBudgetTracker.Config(10, 150_000, 30_000L),
                ModpackBlockMatcher.Scope.ALL_VANILLA, true, 1000, null, workspace), updates::add);
        var result = orch.run("Build a windmill", "player-image");
        assertEquals(List.of("windmill"), result.acceptedModuleIds(), result.summary());
        assertEquals(3, prompts.size());
        assertEquals(1, new HashSet<>(prompts).size());
        assertEquals(attempts.get() - 3, captures.get());
        assertTrue(updates.stream().anyMatch(s -> s.contains("429") && s.contains("1/10")));
        assertTrue(updates.stream().anyMatch(s -> s.contains("502") && s.contains("2/10")));
        assertEquals(0, result.callLog().get(1).promptTokens());
    }

    @Test
    void cancellingDuringRateLimitOrRunningOutOfTimeDoesNotResend() {
        var terrain = TerrainSnapshot.synthetic(16, 16, 16, (x, z) -> 1);
        for (String retryAfter : List.of("15", "300")) {
            var calls = new AtomicInteger();
            var holder = new java.util.concurrent.atomic.AtomicReference<MasterArchitectOrchestrator>();
            var orch = new MasterArchitectOrchestrator(terrain.innerBox(), terrain, (messages, input, image, callback) -> {
                calls.incrementAndGet();
                return CompletableFuture.failedFuture(new OpenAiArchitectClient.HttpFailure(429, retryAfter, "busy"));
            }, null, new MasterArchitectOrchestrator.Options(new AgentBudgetTracker.Config(12, 100_000, 40_000L),
                    ModpackBlockMatcher.Scope.ALL_VANILLA, false, 500L, null), update -> {
                if (update.contains("429") && update.contains("1/10")) holder.get().budget().cancel();
            });
            holder.set(orch);
            var result = orch.run("Build a terrace", null);
            assertEquals(1, calls.get());
            assertEquals(retryAfter.equals("15"), orch.budget().isCancelled());
            if (retryAfter.equals("300")) assertTrue(result.summary().contains("剩余时间"), result.summary());
        }
    }

    private static OpenAiArchitectClient.ConnectionFailure handshakeFailure() {
        return new OpenAiArchitectClient.ConnectionFailure(
                new javax.net.ssl.SSLHandshakeException("Remote host terminated the handshake"), false);
    }

    // ==================== 3. Global Budget Cutoff & Capture Timeout Resilience ====================

    @Test
    void respectsGlobalBudgetAndDeliversConstructionOnCaptureTimeout() {
        SelectionBox box = new SelectionBox(BlockPos.ZERO, new BlockPos(31, 31, 31));
        TerrainSnapshot flat = TerrainSnapshot.synthetic(32, 32, 32, (x, z) -> 1);
        PonderCaptureCoordinator.CaptureGateway successCapture = (job, id, version, preset, focus, anchor, facing, terrain, blocks) ->
                CompletableFuture.completedFuture(new PonderCaptureCoordinator.CaptureResult(id, version, preset, 45f, 30f, 1f, "iVBORw0KGgo=", null));
        PonderCaptureCoordinator.CaptureGateway timeoutCapture = (job, id, version, preset, focus, anchor, facing, terrain, blocks) ->
                new CompletableFuture<>();

        AtomicInteger stepB = new AtomicInteger();
        MasterArchitectOrchestrator.LlmGateway budgetLlm = (msgs, userText, img, cb) -> {
            String out = switch (stepB.incrementAndGet()) {
                case 1 -> """
                        {"action":"build","step":{"id":"m1","purpose":"base"},
                         "script":"box(6,2,6,12,2,12,'foundation');",
                         "palette":{"foundation":{"color":"#707478","texture":"stone"}}}
                        """;
                case 2 -> """
                        {"action":"terrain","min_x":4,"max_x":14,"min_z":4,"max_z":14}
                        """;
                default -> "{\"action\":\"finish\"}";
            };
            return CompletableFuture.completedFuture(reply(out));
        };

        MasterArchitectOrchestrator orchB = new MasterArchitectOrchestrator(
                box, flat, budgetLlm, successCapture,
                new MasterArchitectOrchestrator.Options(
                        new AgentBudgetTracker.Config(2, 100_000, 30_000L),
                        ModpackBlockMatcher.Scope.SURVIVAL, true, 500L, null),
                null
        );
        MasterArchitectOrchestrator.MasterRunResult resB = orchB.run("2 modules", null);
        assertEquals(2, orchB.budget().getApiCallsUsed(), "Must strictly obey maxApiCalls=2");
        assertTrue(resB.stoppedByBudgetOrTimeout(), "Must report budget stop");
        assertEquals(List.of("m1"), resB.acceptedModuleIds(), "Already-accepted module m1 must be preserved on budget stop");
        assertFalse(resB.compiledBlocks().isEmpty(), "Accepted m1 compiled blocks must remain available for preview & blueprint");

        AtomicInteger stepC = new AtomicInteger();
        MasterArchitectOrchestrator.LlmGateway timeoutLlm = (msgs, userText, img, cb) -> {
            String out = switch (stepC.incrementAndGet()) {
                case 1 -> """
                        {"action":"build","step":{"id":"m1","purpose":"base"},
                         "script":"box(6,2,6,12,2,12,'foundation');",
                         "palette":{"foundation":{"color":"#707478","texture":"stone"}}}
                        """;
                case 2 -> {
                    assertTrue(userText.contains("Accepted m1"), userText);
                    assertTrue(userText.contains("Ponder capture unavailable"), userText);
                    assertNull(img);
                    yield "{\"action\":\"finish\",\"panorama\":false}";
                }
                default -> throw new AssertionError(userText);
            };
            return CompletableFuture.completedFuture(reply(out));
        };

        var orchC = new MasterArchitectOrchestrator(box, flat, timeoutLlm, timeoutCapture,
                new MasterArchitectOrchestrator.Options(new AgentBudgetTracker.Config(4, 100_000, 30_000L),
                        ModpackBlockMatcher.Scope.SURVIVAL, true, 100L, null), null);
        var resC = orchC.run("1 module with capture timeout", null);
        assertEquals(2, orchC.budget().getApiCallsUsed());
        assertEquals(List.of("m1"), resC.acceptedModuleIds());
        assertFalse(resC.compiledBlocks().isEmpty());
    }

    @Test
    void normalizesOpenAiBaseEndpointsToChatCompletions() {
        assertEquals("https://api.smallice.xyz/v1/chat/completions",
                OpenAiArchitectClient.normalizeChatCompletionsEndpoint("https://api.smallice.xyz/v1"));
        assertEquals("https://api.smallice.xyz/v1/chat/completions",
                OpenAiArchitectClient.normalizeChatCompletionsEndpoint("https://api.smallice.xyz/v1/"));
        assertEquals("https://api.deepseek.com/v1/chat/completions",
                OpenAiArchitectClient.normalizeChatCompletionsEndpoint("https://api.deepseek.com"));
        assertEquals("https://api.openai.com/v1/chat/completions",
                OpenAiArchitectClient.normalizeChatCompletionsEndpoint("https://api.openai.com/v1/chat/completions"));
    }

    @Test
    void normalizesModelsEndpointAndParsesProviderModelsAndReasoningEfforts() {
        assertEquals("https://api.smallice.xyz/v1/models",
                OpenAiArchitectClient.normalizeModelsEndpoint("https://api.smallice.xyz/v1"));
        assertEquals("https://api.smallice.xyz/v1/models",
                OpenAiArchitectClient.normalizeModelsEndpoint("https://api.smallice.xyz/v1/chat/completions"));
        assertEquals("https://api.deepseek.com/v1/models",
                OpenAiArchitectClient.normalizeModelsEndpoint("https://api.deepseek.com"));
        assertEquals("https://api.openai.com/v1/models",
                OpenAiArchitectClient.normalizeModelsEndpoint("https://api.openai.com/v1/models"));

        String providerJson = """
                {
                  "object": "list",
                  "data": [
                    {"id": "gpt-6.2-sol", "supported_reasoning_efforts": ["low", "medium", "high", "xhigh"]},
                    {"id": "deepseek-chat"},
                    {"id": "claude-sonnet-4", "reasoning": {"efforts": ["none", "low", "high"]}}
                  ]
                }
                """;
        OpenAiArchitectClient.ProviderCatalog catalog = OpenAiArchitectClient.parseModelsResponse(
                "https://api.smallice.xyz/v1/models", providerJson);
        assertEquals(3, catalog.models().size());
        assertEquals(List.of("", "low", "medium", "high", "xhigh"),
                OpenAiArchitectClient.getReasoningOptionsForModel(catalog, "gpt-6.2-sol"));
        assertEquals(List.of("", "none", "low", "high"),
                OpenAiArchitectClient.getReasoningOptionsForModel(catalog, "claude-sonnet-4"));
        assertEquals(OpenAiArchitectClient.DEFAULT_REASONING_EFFORTS,
                OpenAiArchitectClient.getReasoningOptionsForModel(catalog, "deepseek-chat"));
    }

    @Test
    void fillColumnProtectsAcceptedBlocksAndClearanceAndClipsToBounds() {
        TerrainSnapshot terrain = TerrainSnapshot.synthetic(8, 8, 8, (x, z) -> 0);
        LayeredVoxelStore store = new LayeredVoxelStore(terrain);
        var rock = new VoxelScriptEngine.TaggedVoxel(VoxelScriptEngine.BlockShape.BLOCK, "rock", null, null, false, false);
        var air = new VoxelScriptEngine.TaggedVoxel(VoxelScriptEngine.BlockShape.AIR, "air", null, null, false, false);
        store.commitCandidate(new LayeredVoxelStore.ModuleLayer("previous", 1, "",
                Map.of(new BlockPos(3, 3, 4), rock, new BlockPos(3, 5, 4), air),
                Map.of(), Map.of(), Map.of(), 0L, 0L));
        var bounds = new MasterPlan.ModuleBounds(2, 2, 2, 6, 9, 6);
        var module = new MasterPlan.ModuleSpec("new", "Terrain", "", bounds, List.of(), List.of(), List.of(),
                new MasterPlan.TerrainConstraint("auto", 0, 0, 0, 0, false, false), List.of(), "OBLIQUE_OVERVIEW");
        var result = RhinoModuleExecutor.execute("""
                fillColumn(3, 4, -100, 100, ' ROCK ');
                fillColumn(3, 4, 3, 3, 'not_written');
                fillColumn(3, 4, 6, 2, 'empty');
                fillColumn(0, 4, 2, 6, 'outside');
                fillColumn(3, 4, 7, 7, 'air');
                """, module, terrain.innerBox(), store.createReadOnlyUpstreamView("new"));
        assertEquals(Map.of(new BlockPos(3, 2, 4), rock, new BlockPos(3, 4, 4), rock,
                new BlockPos(3, 6, 4), rock, new BlockPos(3, 7, 4), air), result.voxels());
        assertEquals(Set.of("rock"), result.usedTags());
        assertEquals(Map.of("rock", Set.of(VoxelScriptEngine.BlockShape.BLOCK)), result.tagShapes());
    }

    @Test
    void rhinoLimitReturnsRecoverableErrorAndDirectEditsPatchStagedScript(@TempDir Path workspace) throws Exception {
        TerrainSnapshot terrain = TerrainSnapshot.synthetic(16, 16, 16, (x, z) -> 1);
        AtomicInteger turn = new AtomicInteger();
        MasterArchitectOrchestrator.LlmGateway llm = (messages, input, img, cb) -> {
            String out = switch (turn.incrementAndGet()) {
                case 1 -> """
                        {"action":"build","step":{"id":"landform","purpose":"Fill terrain"},
                         "script":"while (true) { var first = 1; }",
                         "palette":{"rock":{"color":"#707478","texture":"stone"}}}
                        """;
                case 2 -> {
                    assertTrue(input.contains("safety instruction limit (100000000)"), input);
                    assertTrue(input.contains("landform-v33.js"), input);
                    yield AgentWorkspace.json(Map.of("action", "build",
                            "step", Map.of("id", "landform", "purpose", "Fill terrain"),
                            "file", "landform-v33.js",
                            "edits", List.of(Map.of("start_line", 1, "end_line", 1, "replace", "fillColumn(6, 6, 2, 6, 'rock');")),
                            "palette", Map.of("rock", Map.of("color", "#707478", "texture", "stone"))));
                }
                case 3 -> "{\"action\":\"finish\"}";
                default -> throw new AssertionError(input);
            };
            return CompletableFuture.completedFuture(reply(out));
        };
        PonderCaptureCoordinator.CaptureGateway capture = (job, id, version, preset, focus, anchor, facing, includeTerrain, blocks) ->
                CompletableFuture.failedFuture(new AssertionError("Visual review is disabled"));
        var orchestrator = new MasterArchitectOrchestrator(terrain.innerBox(), terrain, llm, capture,
                new MasterArchitectOrchestrator.Options(new AgentBudgetTracker.Config(12, 100_000, 60_000L),
                        ModpackBlockMatcher.Scope.SURVIVAL, false, 500L, null, workspace), null);
        var result = orchestrator.run("Build a small stone landform", null);
        assertEquals(List.of("landform"), result.acceptedModuleIds(), result.summary());
        assertEquals(5, result.compiledBlocks().size());
    }

    @Test
    void localRhinoErrorSupportsPagedReadScriptAndDirectViewSteersPonderCamera(@TempDir Path workspace) throws Exception {
        String paddingLine = "// Pad the script to exercise paged reads.\n";
        String brokenLine = "undefinedHelperCall(1, 2, 3);";
        String fixedLine = "box(9, 2, 9, 17, 3, 17, 'foundation'); setAnchor('deck_front', 13, 4, 17, 'terrace', 'south');";
        SelectionBox box = new SelectionBox(new BlockPos(0, 64, 0), new BlockPos(31, 95, 31));
        TerrainSnapshot flat = TerrainSnapshot.synthetic(32, 32, 32, (x, z) -> 2);

        AtomicInteger turn = new AtomicInteger(0);
        List<String> failedPrompts = new ArrayList<>();
        List<String> capturedAngles = new ArrayList<>();

        MasterArchitectOrchestrator.LlmGateway mockLlm = (msgs, userText, img, cb) -> {
            if (turn.get() == 3 && failedPrompts.size() < 2) {
                failedPrompts.add(userText);
                return CompletableFuture.failedFuture(handshakeFailure());
            }
            int c = turn.incrementAndGet();
            String out = switch (c) {
                case 1 -> AgentWorkspace.json(Map.of("action", "build",
                        "step", Map.of("id", "terrace", "name", "Terrace", "camera_preset", "ENTRANCE_FRONT"),
                        "script", paddingLine.repeat(175) + brokenLine,
                        "palette", Map.of("foundation", Map.of("color", "#7A7D82", "texture", "stone"))));
                case 2 -> {
                    assertTrue(userText.contains("terrace-v33.js"), userText);
                    yield "{\"action\":\"read_script\",\"step_id\":\"terrace\",\"file\":\"terrace-v33.js\",\"offset\":6000}";
                }
                case 3 -> {
                    assertTrue(userText.contains("offset=6000 | next_offset=-1"), userText);
                    assertTrue(userText.contains("176 | " + brokenLine), userText);
                    yield AgentWorkspace.json(Map.of("action", "build",
                            "step", Map.of("id", "terrace", "name", "Terrace", "camera_preset", "ENTRANCE_FRONT"),
                            "file", "terrace-v33.js",
                            "edits", List.of(Map.of("start_line", 1, "end_line", 1, "replace", ""),
                                    Map.of("start_line", 176, "end_line", 176, "replace", fixedLine)),
                            "palette", Map.of("foundation", Map.of("color", "#7A7D82", "texture", "stone"))));
                }
                case 4 -> {
                    assertEquals(List.of(userText, userText), failedPrompts);
                    assertEquals("FAKE_PNG_BASE64", img);
                    yield "{\"action\":\"view\",\"step_id\":\"terrace\",\"camera_preset\":\"BACK_OVERVIEW\",\"yaw\":210,\"pitch\":34,\"zoom\":1.15}";
                }
                case 5 -> {
                    assertEquals("FAKE_PNG_BASE64", img);
                    yield "{\"action\":\"finish\",\"panorama\":false}";
                }
                default -> throw new AssertionError(userText);
            };
            return CompletableFuture.completedFuture(reply(out));
        };

        PonderCaptureCoordinator.CaptureGateway mockCapture = new PonderCaptureCoordinator.CaptureGateway() {
            @Override
            public CompletableFuture<PonderCaptureCoordinator.CaptureResult> capture(
                    String taskId, String modId, int ver, PonderCaptureCoordinator.CameraPreset preset,
                    SelectionBox focus, BlockPos anchor, String facing, boolean includeTerrain,
                    Map<BlockPos, BlockState> blocks) {
                return captureWithOverrides(taskId, modId, ver, preset, focus, anchor, facing, includeTerrain, blocks, null, null, null);
            }

            @Override
            public CompletableFuture<PonderCaptureCoordinator.CaptureResult> captureWithOverrides(
                    String taskId, String modId, int ver, PonderCaptureCoordinator.CameraPreset preset,
                    SelectionBox focus, BlockPos anchor, String facing, boolean includeTerrain,
                    Map<BlockPos, BlockState> blocks, Float customYaw, Float customPitch, Float customZoom) {
                PonderCaptureCoordinator.CameraPose pose = PonderCaptureCoordinator.computePose(
                        preset, focus, anchor, facing, customYaw, customPitch, customZoom);
                capturedAngles.add(modId + ":" + preset.name() + ":" + Math.round(pose.yaw()) + ":" + Math.round(pose.pitch()));
                return CompletableFuture.completedFuture(new PonderCaptureCoordinator.CaptureResult(
                        modId, ver, preset, pose.yaw(), pose.pitch(), pose.zoom(), "FAKE_PNG_BASE64", null));
            }
        };

        MasterArchitectOrchestrator orch = new MasterArchitectOrchestrator(
                box, flat, mockLlm, mockCapture,
                new MasterArchitectOrchestrator.Options(
                        new AgentBudgetTracker.Config(15, 100_000, 60_000L),
                        ModpackBlockMatcher.Scope.SURVIVAL, true, 2000L, null, workspace),
                null
        );

        MasterArchitectOrchestrator.MasterRunResult res = orch.run("Build a low stone terrace", null);
        Path taskWorkspace = workspace.resolve(orch.taskId());
        assertEquals(paddingLine.repeat(175) + brokenLine, Files.readString(taskWorkspace.resolve("terrace-v33.js")));
        assertEquals(paddingLine.repeat(174) + fixedLine, Files.readString(taskWorkspace.resolve("terrace-v97.js")));
        assertEquals(List.of("terrace"), res.acceptedModuleIds(), res.summary());
        assertTrue(capturedAngles.stream().anyMatch(s -> s.equals("terrace:BACK_OVERVIEW:210:34")),
                "Ponder camera must actively steer to BACK_OVERVIEW yaw=210 pitch=34, got: " + capturedAngles);
    }

    @Test
    void retriesOneEmptyModelResponseAndKeepsRawTerrainOutOfGameChat(@TempDir Path workspace) throws Exception {
        SelectionBox box = new SelectionBox(BlockPos.ZERO, new BlockPos(31, 15, 31));
        TerrainSnapshot terrain = TerrainSnapshot.synthetic(32, 16, 32, (x, z) -> 1);
        List<String> progress = new ArrayList<>();
        AtomicInteger calls = new AtomicInteger();
        MasterArchitectOrchestrator.LlmGateway model = (messages, input, image, callback) -> {
            int call = calls.incrementAndGet();
            if (call == 2) {
                return CompletableFuture.failedFuture(new OpenAiArchitectClient.EmptyModelResponseException(
                        "stop", 569, new OpenAiArchitectClient.LlmCallResult("", 100, 70, true, 5)));
            }
            String action = switch (call) {
                case 1 -> "{\"action\":\"terrain\",\"min_x\":0,\"max_x\":24,\"min_z\":0,\"max_z\":24}";
                case 3 -> {
                    assertTrue(input.contains("sampled_ground_y_grid"));
                    assertTrue(input.contains("The previous response had no final output."));
                    yield """
                            {"action":"build","step":{"id":"court"},
                             "script":"box(8,2,8,12,2,12,'foundation');",
                             "palette":{"foundation":{"color":"#707478","texture":"stone"}}}
                            """;
                }
                case 4 -> "{\"action\":\"finish\"}";
                default -> throw new AssertionError(input);
            };
            return CompletableFuture.completedFuture(reply(action));
        };
        var orchestrator = new MasterArchitectOrchestrator(box, terrain, model,
                (task, step, version, preset, focus, anchor, facing, surroundings, blocks) -> {
                    throw new AssertionError("Disabled vision");
                }, new MasterArchitectOrchestrator.Options(new AgentBudgetTracker.Config(6, 150_000, 30_000L),
                ModpackBlockMatcher.Scope.ALL_VANILLA, false, 1000, null, workspace), progress::add);
        var result = orchestrator.run("Build nearby courtyard", null);
        assertEquals(List.of("court"), result.acceptedModuleIds(), result.summary());
        assertEquals(4, calls.get());
        var firstFailure = result.callLog().stream().filter(call -> call.stage().equals("DECIDE_ERR")).findFirst().orElseThrow();
        assertEquals(70, firstFailure.completionTokens());
        assertTrue(progress.stream().anyMatch(text -> text.contains("已踏勘 X 0 至 24")));
        assertTrue(progress.stream().noneMatch(text -> text.contains("region_x") || text.contains("sampled_ground_y_grid")));
        assertTrue(Files.readString(workspace.resolve(result.taskId()).resolve("turn-001-result.txt")).contains("sampled_ground_y_grid"));
    }

    @Test
    void buildsAndRevisesAcrossTheSharedSiteUsingDeclaredConnections(@TempDir Path workspace) throws Exception {
        SelectionBox box = new SelectionBox(BlockPos.ZERO, new BlockPos(31, 15, 31));
        TerrainSnapshot terrain = TerrainSnapshot.synthetic(32, 16, 32, (x, z) -> 1);
        AtomicInteger decision = new AtomicInteger();
        Set<String> taskIds = new HashSet<>();
        List<Map<BlockPos, BlockState>> panoramas = new ArrayList<>();
        String terrace = """
                box(10, 2, 10, 20, 3, 19, 'foundation');
                box(10, 2, 20, 20, 2, 20, 'foundation');
                box(14, 3, 20, 16, 3, 20, 'foundation');
                setAnchor('terrace_entry', 15, 4, 20, 'walkway', 'south');
                """;
        String roadScript = """
                var a = anchor('terrace_entry');
                var edge = acceptedAt(a.x, a.y - 1, a.z);
                if (!edge || edge.shape !== 'block' || edge.tag !== 'foundation') throw Error('missing accepted edge');
                box(14, 2, 21, 16, a.y - 1, 21, 'foundation');
                box(14, 2, 22, 16, 2, 23, 'foundation');
                """;
        MasterArchitectOrchestrator.LlmGateway model = (messages, input, image, progress) -> {
            assertTrue(messages.getFirst().content().contains("SmartBuilder building agent"));
            taskIds.add(input.lines().findFirst().orElseThrow());
            String output = switch (decision.incrementAndGet()) {
                case 1 -> """
                        {"action":"terrain","min_x":6,"max_x":24,"min_z":6,"max_z":23,
                         "footprint_x":11,"footprint_z":11,
                         "plan":{"title":"Temple courtyard","layout":"Courtyard first, south-facing approach next."}}
                        """;
                case 2 -> {
                    assertTrue(input.contains("PLACEMENT CANDIDATES"));
                    yield AgentWorkspace.json(Map.of("action", "build",
                            "step", Map.of("id", "terrace", "purpose", "courtyard",
                                    "output_anchors", List.of(Map.of("name", "terrace_entry", "x", 15, "y", 3, "z", 20, "role", "walkway"))),
                            "script", terrace,
                            "palette", Map.of("foundation", Map.of("color", "#707478", "texture", "stone"))));
                }
                case 3 -> {
                    assertTrue(input.contains("Accepted terrace"));
                    assertTrue(input.contains("\"terrace_entry\":{\"name\":\"terrace_entry\",\"x\":15,\"y\":4,\"z\":20"), input);
                    yield AgentWorkspace.json(Map.of("action", "build",
                            "step", Map.of("id", "road", "purpose", "south approach",
                                    "depends_on", List.of("terrace"), "input_anchors", List.of("terrace_entry"),
                                    "output_anchors", List.of(Map.of("name", "road_top", "x", 15, "y", 4, "z", 21, "role", "road"))),
                            "script", roadScript));
                }
                case 4 -> {
                    assertTrue(input.contains("\"id\":\"road\""));
                    yield AgentWorkspace.json(Map.of("action", "revise", "step_id", "terrace",
                            "script", terrace + "box(8, 2, 10, 9, 3, 19, 'foundation'); box(10, 4, 10, 10, 4, 16, 'parapet');",
                            "palette", Map.of("parapet", Map.of("color", "#707478", "texture", "stone"))));
                }
                case 5 -> "{\"action\":\"finish\"}";
                case 6 -> {
                    assertNotNull(image, "Finish must receive the panorama of the final composite");
                    assertTrue(input.contains("Attached Ponder view of accepted scene v3"));
                    yield "{\"action\":\"finish\",\"summary\":\"Courtyard and approach ready\"}";
                }
                default -> throw new AssertionError("Unexpected decision: " + input);
            };
            return CompletableFuture.completedFuture(reply(output));
        };
        PonderCaptureCoordinator.CaptureGateway capture = (job, id, version, preset, focus, anchor, facing, surroundings, blocks) -> {
            if (preset == PonderCaptureCoordinator.CameraPreset.FULL_PANORAMA) panoramas.add(Map.copyOf(blocks));
            return CompletableFuture.completedFuture(new PonderCaptureCoordinator.CaptureResult(
                    id, version, preset, 45f, 30f, 1f, "iVBORw0KGgo=", null));
        };
        MasterArchitectOrchestrator orchestrator = new MasterArchitectOrchestrator(box, terrain, model, capture,
                new MasterArchitectOrchestrator.Options(new AgentBudgetTracker.Config(24, 150_000, 30_000L),
                        ModpackBlockMatcher.Scope.ALL_VANILLA, true, 1000, null, workspace), null);

        var result = orchestrator.run("Build a temple courtyard with an approach", null);
        assertEquals(List.of("terrace", "road"), result.acceptedModuleIds(), result.summary());
        assertTrue(result.pendingModulesWithReasons().isEmpty(), result.summary());
        assertFalse(result.stoppedByBudgetOrTimeout());
        assertEquals(4, orchestrator.store().getAcceptedAnchorsSnapshot().get("terrace_entry").y());
        assertTrue(result.compiledBlocks().containsKey(new BlockPos(10, 4, 10)));
        assertTrue(result.compiledBlocks().containsKey(new BlockPos(8, 2, 10)), "Revision may extend beyond the old placement");
        assertTrue(result.compiledBlocks().containsKey(new BlockPos(14, 2, 22)), "Legacy bounds do not restrict the approach");
        assertEquals(Set.of("TASK ID: " + result.taskId()), taskIds);
        assertEquals(List.of(result.compiledBlocks()), panoramas);
        Path artifacts = workspace.resolve(result.taskId());
        var savedScene = JsonParser.parseString(Files.readString(artifacts.resolve("accepted-scene.json"))).getAsJsonObject();
        assertEquals(3, savedScene.get("version").getAsInt());
        assertEquals(result.compiledBlocks().size(), savedScene.getAsJsonArray("blocks").size());
        assertTrue(Files.isRegularFile(artifacts.resolve("api-calls.json")));
        assertTrue(Files.isRegularFile(artifacts.resolve("layout-modules.json")));
        assertTrue(Files.isRegularFile(artifacts.resolve("terrace-v129.js")));
        assertFalse(Files.exists(artifacts.resolve("terrace-v129-geometry.txt")));
    }

}
