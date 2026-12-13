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
 * Automated verification suite covering Section 8 acceptance scenarios of
 * SmartBuilder Master Architect Agent Specification:
 * 1. DAG validation & cycle detection
 * 2. Flat-ground & slope terrain adaptation, floating & exposed-wall rejection, measured anchor drift, layer retraction
 * 3. Material family coherence & surface color cache reload invalidation
 * 4. Targeted Ponder capture + Geometry vs Color rework separation
 * 5. No-progress stopping rule, capture timeout resilience, and global API call budget cutoff.
 */
class MasterArchitectAgentTest {

    @BeforeAll
    static void bootstrapMinecraftRegistries() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    private static String buildAction(String planJson, int index) {
        JsonObject plan = JsonParser.parseString(planJson).getAsJsonObject();
        var modules = plan.remove("modules").getAsJsonArray();
        JsonObject action = new JsonObject();
        action.addProperty("action", "build");
        action.add("plan", plan);
        action.add("module", modules.get(index));
        return action.toString();
    }

    private static OpenAiArchitectClient.LlmCallResult reply(String content) {
        return new OpenAiArchitectClient.LlmCallResult(content, 100, 50, true, 5);
    }

    // ==================== 1. MasterPlan DAG Validation & Cycle Detection ====================

    @Test
    void masterPlanRejectsCyclesAndUnknownReferences() {
        SelectionBox box = new SelectionBox(BlockPos.ZERO, new BlockPos(31, 31, 31));
        TerrainSnapshot flat = TerrainSnapshot.synthetic(32, 32, 32, (x, z) -> 1);

        String cyclicJson = """
                {
                  "title": "Cyclic Test",
                  "summary": "bad plan",
                  "global_style": "stone",
                  "modules": [
                    {"id": "a", "name": "A", "bounds": {"min_x":0,"min_y":0,"min_z":0,"max_x":10,"max_y":10,"max_z":10}, "depends_on": ["b"]},
                    {"id": "b", "name": "B", "bounds": {"min_x":11,"min_y":0,"min_z":0,"max_x":20,"max_y":10,"max_z":10}, "depends_on": ["a"]}
                  ]
                }
                """;
        MasterPlan plan = MasterPlan.parse(cyclicJson, 1, box, flat);
        MasterPlan.ValidationResult res = MasterPlan.validateAndToposort(plan, box);
        assertFalse(res.valid(), "Cyclic dependency must fail validation");
        assertTrue(res.errors().stream().anyMatch(e -> e.contains("Cyclic dependency")), "Must report cycle: " + res.errors());
    }

    // ==================== 2. Terrain Adaptation, Rejection, Anchor Drift & Layer Retraction ====================

    @Test
    void rejectsFloatingAndExposedTallPedestalWhileAcceptingLowFlatTerrace() {
        SelectionBox box = new SelectionBox(BlockPos.ZERO, new BlockPos(31, 31, 31));
        TerrainSnapshot flat = TerrainSnapshot.synthetic(32, 32, 32, (x, z) -> 1);
        LayeredVoxelStore store = new LayeredVoxelStore(flat);
        LayeredVoxelStore.LayeredSiteView view = store.createReadOnlyUpstreamView("terrace");

        MasterPlan.ModuleBounds bounds = new MasterPlan.ModuleBounds(4, 0, 4, 24, 16, 24);
        MasterPlan.TerrainConstraint flatConstraint = new MasterPlan.TerrainConstraint(
                "flat_grounded", 2, 2, 2, 4, false, true);
        MasterPlan.ModuleSpec mod = new MasterPlan.ModuleSpec(
                "terrace", "Terrace", "Low flat base", bounds, List.of(), List.of(),
                List.of(new MasterPlan.AnchorSpec("terrace_entry", 14, 3, 20, "terrace", "south")),
                flatConstraint, List.of("Grounded low base"), "SLOPE_FOOT_CLOSEUP");

        // Case A: Floating candidate -> MUST BE REJECTED
        String floatingJs = "box(8, 8, 8, 18, 9, 18, 'foundation');";
        RhinoModuleExecutor.ModuleExecResult floatExec = RhinoModuleExecutor.execute(floatingJs, mod, box, view);
        ModuleGeometryValidator.ValidationReport floatReport = ModuleGeometryValidator.validate(mod, floatExec, box, view);
        assertFalse(floatReport.passed(), "Floating platform must be rejected");
        assertTrue(floatReport.issues().stream().anyMatch(i -> "FLOATING_STRUCTURE".equals(i.code())));

        // Case B: Grounded at bottom, but 6-block tall exposed pedestal on flat grass -> MUST BE REJECTED
        String tallPedestalJs = "box(6, 2, 6, 20, 7, 20, 'foundation');";
        RhinoModuleExecutor.ModuleExecResult tallExec = RhinoModuleExecutor.execute(tallPedestalJs, mod, box, view);
        ModuleGeometryValidator.ValidationReport tallReport = ModuleGeometryValidator.validate(mod, tallExec, box, view);
        assertFalse(tallReport.passed(), "6-block tall exposed pedestal on flat grass must be rejected");
        assertTrue(tallReport.issues().stream().anyMatch(i ->
                "EXPOSED_WALL_EXCEEDED".equals(i.code()) || "FILL_THICKNESS_EXCEEDED".equals(i.code())),
                "Expected exposed wall or fill rejection, got: " + tallReport.issues());

        // Case C: Low 1-block stepped terrace grounded directly on flat grass (y=2, origY=1) -> MUST PASS
        String lowTerraceJs = """
                box(8, 2, 8, 20, 2, 20, 'foundation');
                setAnchor('terrace_entry', 14, 3, 20, 'terrace', 'south');
                """;
        RhinoModuleExecutor.ModuleExecResult lowExec = RhinoModuleExecutor.execute(lowTerraceJs, mod, box, view);
        ModuleGeometryValidator.ValidationReport lowReport = ModuleGeometryValidator.validate(mod, lowExec, box, view);
        assertTrue(lowReport.passed(), "Low 1-block terrace on flat grass should pass, issues: " + lowReport.issues());
        assertEquals(3, lowReport.measuredAnchors().get("terrace_entry").y());
    }

    @Test
    void slopeRejectsFlatTallCliffAndAcceptsSteppedTerraces() {
        SelectionBox box = new SelectionBox(BlockPos.ZERO, new BlockPos(31, 31, 31));
        // Terrain rises steadily from z=24 (y=1) to z=8 (y=9)
        TerrainSnapshot slope = TerrainSnapshot.synthetic(32, 32, 32, (x, z) -> Math.max(1, Math.min(9, 1 + (24 - z) / 2)));
        LayeredVoxelStore store = new LayeredVoxelStore(slope);
        LayeredVoxelStore.LayeredSiteView view = store.createReadOnlyUpstreamView("slope_terrace");

        MasterPlan.ModuleBounds bounds = new MasterPlan.ModuleBounds(6, 0, 6, 24, 20, 24);
        MasterPlan.TerrainConstraint slopeConstraint = new MasterPlan.TerrainConstraint(
                "sloped_terraced", 3, 3, 3, 4, false, false);
        MasterPlan.ModuleSpec mod = new MasterPlan.ModuleSpec(
                "slope_terrace", "Slope Terrace", "Stepped mountain terrace", bounds, List.of(), List.of(),
                List.of(), slopeConstraint, List.of(), "SLOPE_FOOT_CLOSEUP");

        // Flat cliff pedestal filled from origGroundY up to y=9 all the way to z=22 (8-block exposed cliff!) -> REJECT
        String flatCliffJs = """
                for (var x = 8; x <= 22; x++) {
                  for (var z = 8; z <= 22; z++) {
                    var g = origGroundY(x, z);
                    for (var y = g + 1; y <= 9; y++) set(x, y, z, 'terrace');
                  }
                }
                """;
        ModuleGeometryValidator.ValidationReport cliffReport = ModuleGeometryValidator.validate(
                mod, RhinoModuleExecutor.execute(flatCliffJs, mod, box, view), box, view);
        assertFalse(cliffReport.passed(), "Un-terraced tall retaining cliff on slope must be rejected");

        // Stepped terraces following slope contour (only 1-2 blocks above local ground!) -> PASS
        String steppedJs = """
                for (var x = 8; x <= 22; x++) {
                  for (var z = 8; z <= 22; z++) {
                    var g = origGroundY(x, z);
                    var stepTop = g + 1;
                    set(x, stepTop, z, 'terrace');
                  }
                }
                """;
        ModuleGeometryValidator.ValidationReport steppedReport = ModuleGeometryValidator.validate(
                mod, RhinoModuleExecutor.execute(steppedJs, mod, box, view), box, view);
        assertTrue(steppedReport.passed(), "Stepped terrace following slope should pass, issues: " + steppedReport.issues());
    }

    @Test
    void measuredAnchorDriftPropagatesToDownstreamRoadAndLayerRetractionRemovesOldEaves() {
        SelectionBox box = new SelectionBox(BlockPos.ZERO, new BlockPos(31, 31, 31));
        TerrainSnapshot flat = TerrainSnapshot.synthetic(32, 32, 32, (x, z) -> 1);
        LayeredVoxelStore store = new LayeredVoxelStore(flat);

        // 1. Terrace planned at y=3, but script builds it 1 block HIGHER (solid blocks at y=2..3 -> footY = 4!)
        MasterPlan.ModuleBounds terraceBounds = new MasterPlan.ModuleBounds(8, 0, 8, 22, 16, 20);
        MasterPlan.ModuleSpec terraceMod = new MasterPlan.ModuleSpec(
                "terrace", "Terrace", "Raised pad", terraceBounds, List.of(), List.of(),
                List.of(new MasterPlan.AnchorSpec("terrace_entry", 15, 3, 20, "terrace", "south")),
                new MasterPlan.TerrainConstraint("flat_grounded", 2, 3, 3, 4, false, true),
                List.of(), "OBLIQUE_OVERVIEW");

        String terraceJs = """
                box(10, 2, 10, 20, 3, 20, 'foundation');
                stairs(15, 2, 21, 'stair_stone', 'north', 'bottom');
                """;
        // Note: stairs at z=21 is outside terraceBounds (maxZ=20), so keep step inside bounds at z=20 and deck z=10..19:
        String terraceJsClean = """
                box(10, 2, 10, 20, 3, 19, 'foundation');
                box(10, 2, 20, 20, 2, 20, 'foundation');
                box(14, 3, 20, 16, 3, 20, 'foundation');
                """;
        RhinoModuleExecutor.ModuleExecResult tExec = RhinoModuleExecutor.execute(terraceJsClean, terraceMod, box, store.createReadOnlyUpstreamView("terrace"));
        ModuleGeometryValidator.ValidationReport tRep = ModuleGeometryValidator.validate(terraceMod, tExec, box, store.createReadOnlyUpstreamView("terrace"));
        // Verify measured anchor snapped to ACTUAL realized footY=4 (1 block higher than planned y=3!)
        assertEquals(4, tRep.measuredAnchors().get("terrace_entry").y(), "Validator must snap anchor to actual realized surface + 1");

        store.commitCandidate(new LayeredVoxelStore.ModuleLayer(
                "terrace", 1, terraceJsClean, tExec.voxels(), tRep.measuredAnchors(), Map.of(), Map.of(), 1L, 1L));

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
                new MasterArchitectOrchestrator.Options(new AgentBudgetTracker.Config(1, 100_000, 60_000L, 1, 1, 1),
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
                }, new MasterArchitectOrchestrator.Options(new AgentBudgetTracker.Config(10, 150_000, 30_000L, 0, 0, 1),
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
            }, null, new MasterArchitectOrchestrator.Options(new AgentBudgetTracker.Config(12, 100_000, 40_000L, 1, 1, 1),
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

    // ==================== 4. Targeted Ponder Capture + Geometry & Color Rework Isolation ====================

    @Test
    void orchestratorRoutesVisualGeometryAndColorReworkIndependentlyWithSameCamera() {
        SelectionBox box = new SelectionBox(BlockPos.ZERO, new BlockPos(31, 31, 31));
        TerrainSnapshot flat = TerrainSnapshot.synthetic(32, 32, 32, (x, z) -> 1);

        List<String> captureLog = new ArrayList<>();
        AtomicInteger llmStep = new AtomicInteger(0);
        AtomicInteger scriptCalls = new AtomicInteger(0);
        AtomicInteger paintCalls = new AtomicInteger(0);

        // Scripted mock LLM simulating Section 8 Test Case 3:
        // 1) Plan (1 module: gate)
        // 2) Gate JS v1 -> Rhino executes, then paints -> Ponder capture #1 -> Vision returns GEOMETRY_ISSUE (eave overhang too low)
        // 3) Gate JS v2 (ONLY geometry reworked, palette reused!) -> Ponder capture #2 (same ENTRANCE_FRONT, new version!) -> Vision returns COLOR_ISSUE (roof too light)
        // 4) Gate Paint v2 (ONLY roof_main repainted, NO new script call!) -> Ponder capture #3 (same ENTRANCE_FRONT!) -> Vision returns PASS
        // 5) Panorama capture -> Vision returns PASS
        MasterArchitectOrchestrator.LlmGateway mockLlm = (msgs, userText, img, cb) -> {
            int step = llmStep.incrementAndGet();
            String sys = msgs.get(0).content();
            if (sys.contains("You are the SmartBuilder building agent")) {
                if (userText.contains("Accepted gate") || userText.contains("Attached Ponder view of accepted scene")) {
                    return CompletableFuture.completedFuture(reply("{\"action\":\"finish\"}"));
                }
                String plan = """
                        {
                          "title": "Mountain Gate Test",
                          "summary": "Gate test",
                          "global_style": "Dark slate & warm wood",
                          "shared_part_tags": {"roof_main": "dark slate roof", "wall_main": "stone"},
                          "modules": [{
                            "id": "gate",
                            "name": "Mountain Gate",
                            "purpose": "Entrance gate",
                            "bounds": {"min_x": 8, "min_y": 0, "min_z": 8, "max_x": 22, "max_y": 14, "max_z": 22},
                            "depends_on": [],
                            "input_anchors": [],
                            "output_anchors": [{"name": "gate_entry", "x": 15, "y": 2, "z": 18, "role": "entrance", "facing": "south"}],
                            "terrain_constraint": {"support_mode": "flat_grounded", "max_cut_depth": 2, "max_fill_thickness": 2, "max_exposed_wall_height": 2, "max_exposed_wall_run": 4, "allow_floating": false, "require_ground_access": true},
                            "acceptance_criteria": ["Clear doorway", "Dark roof tiles"],
                            "camera_preset": "ENTRANCE_FRONT"
                          }]
                        }
                        """;
                return CompletableFuture.completedFuture(reply(buildAction(plan, 0)));
            }
            if (sys.contains("Procedural Voxel Architect")) {
                int sc = scriptCalls.incrementAndGet();
                String js = sc == 1
                        ? "box(12, 2, 16, 13, 6, 16, 'wall_main');\nbox(17, 2, 16, 18, 6, 16, 'wall_main');\nbox(12, 7, 15, 18, 7, 17, 'roof_main');\nsetAnchor('gate_entry', 15, 2, 18, 'entrance', 'south');"
                        : lineEdit("gate-v33.js", 1, 3, "box(12, 2, 16, 13, 7, 16, 'wall_main');\nbox(17, 2, 16, 18, 7, 16, 'wall_main');\nbox(12, 8, 15, 18, 8, 17, 'roof_main');\nstairs(12, 8, 18, 'roof_main', 'north', 'bottom');");
                return CompletableFuture.completedFuture(new OpenAiArchitectClient.LlmCallResult(js, 400, 150, true, 10));
            }
            if (sys.contains("Architectural Colorist")) {
                int pc = paintCalls.incrementAndGet();
                String pal = (pc == 1)
                        ? "{\"palette\": {\"wall_main\": {\"color\": \"#A8A8A8\", \"texture\": \"stone\", \"variation\": false}, \"roof_main\": {\"color\": \"#E0E0E0\", \"texture\": \"stone\", \"variation\": false}}}"
                        : "{\"palette\": {\"roof_main\": {\"color\": \"#262B33\", \"texture\": \"stone\", \"variation\": false}}}";
                return CompletableFuture.completedFuture(new OpenAiArchitectClient.LlmCallResult(pal, 200, 100, true, 10));
            }
            if (sys.contains("Visual Reviewer")) {
                if (userText.contains("FULL PANORAMA")) {
                    return CompletableFuture.completedFuture(new OpenAiArchitectClient.LlmCallResult("{\"verdict\":\"PASS\"}", 500, 40, true, 10));
                }
                if (scriptCalls.get() == 1) {
                    return CompletableFuture.completedFuture(new OpenAiArchitectClient.LlmCallResult(
                            "{\"verdict\":\"GEOMETRY_ISSUE\",\"module_id\":\"gate\",\"issue\":\"Roof eave too low\",\"fix\":\"Raise roof by 1 block\"}",
                            500, 80, true, 10));
                }
                if (paintCalls.get() == 1) {
                    return CompletableFuture.completedFuture(new OpenAiArchitectClient.LlmCallResult(
                            "{\"verdict\":\"COLOR_ISSUE\",\"module_id\":\"gate\",\"part_tags\":[\"roof_main\"],\"issue\":\"Roof tiles too light\",\"fix\":\"Make roof_main dark slate\"}",
                            500, 80, true, 10));
                }
                return CompletableFuture.completedFuture(new OpenAiArchitectClient.LlmCallResult("{\"verdict\":\"PASS\"}", 500, 40, true, 10));
            }
            throw new AssertionError("Unexpected LLM call at step " + step);
        };

        PonderCaptureCoordinator.CaptureGateway mockCapture = (tId, mId, ver, preset, focus, anc, f, terr, blks) -> {
            captureLog.add(mId + ":v" + ver + ":" + preset.name());
            return CompletableFuture.completedFuture(new PonderCaptureCoordinator.CaptureResult(
                    mId, ver, preset, 14f, 16f, 1.45f, "iVBORw0KGgoAAAANSUhEUgAAAAEAAAAB", null));
        };

        MasterArchitectOrchestrator orch = new MasterArchitectOrchestrator(
                box, flat, mockLlm, mockCapture,
                new MasterArchitectOrchestrator.Options(
                        new AgentBudgetTracker.Config(20, 180_000, 60_000L, 2, 2, 1),
                        ModpackBlockMatcher.Scope.ALL_VANILLA, true, 2_000L, null),
                null
        );

        MasterArchitectOrchestrator.MasterRunResult res = orch.run("Build a mountain gate", null);
        assertEquals(List.of("gate"), res.acceptedModuleIds());
        assertEquals(2, scriptCalls.get(), "Geometry rework must call script exactly twice (initial + 1 geo fix, NOT during color fix!)");
        assertEquals(2, paintCalls.get(), "Color rework must repaint only affected tag after geometry rework");
        assertTrue(captureLog.stream().filter(s -> s.startsWith("gate:") && s.endsWith(":ENTRANCE_FRONT")).count() >= 3,
                "All 3 module reviews must re-capture from the same ENTRANCE_FRONT camera preset: " + captureLog);
        assertFalse(res.compiledBlocks().isEmpty(), "Single-source compiled BlockStates must be non-empty");
    }

    // ==================== 5. No-Progress Stop, Capture Timeout & Global Budget Cutoff ====================

    @Test
    void deliversCurrentBlocksWithNoteAfterRepeatedColorRejection() {
        SelectionBox box = new SelectionBox(BlockPos.ZERO, new BlockPos(31, 31, 31));
        TerrainSnapshot flat = TerrainSnapshot.synthetic(32, 32, 32, (x, z) -> 1);
        String volcano = "{\"action\":\"build\",\"step\":{\"id\":\"volcano_landform\"}}";
        String palette = "{\"palette\":{\"wall_main\":{\"color\":\"#707478\",\"texture\":\"stone\"}}}";
        String rejection = "{\"verdict\":\"COLOR_ISSUE\",\"issue\":\"外坡还是棕色\",\"fix\":\"换成深色岩石\"}";
        AtomicInteger decisions = new AtomicInteger();
        AtomicInteger rejectedReviews = new AtomicInteger();
        MasterArchitectOrchestrator.LlmGateway model = (messages, input, image, progress) -> {
            String system = messages.getFirst().content();
            String answer;
            if (system.contains("SmartBuilder building agent")) {
                answer = switch (decisions.incrementAndGet()) {
                    case 1 -> volcano;
                    case 2 -> {
                        assertTrue(input.contains("Accepted volcano_landform v36"), input);
                        assertTrue(input.contains("配色有保留意见"));
                        assertTrue(input.contains("外坡还是棕色"));
                        assertTrue(input.contains("换成深色岩石"));
                        yield "{\"action\":\"finish\"}";
                    }
                    case 3 -> "{\"action\":\"finish\"}";
                    default -> throw new AssertionError("Unexpected planner call");
                };
            } else if (system.contains("Visual Reviewer")) {
                rejectedReviews.incrementAndGet();
                answer = rejection;
            } else if (system.contains("Colorist")) {
                if (rejectedReviews.get() > 0) {
                    assertTrue(input.contains("外坡还是棕色"));
                    assertTrue(input.contains("supported scopes:"));
                    assertTrue(input.contains("scope=SURVIVAL"));
                    assertTrue(input.contains("BLOCK: [minecraft:"));
                }
                if (rejectedReviews.get() > 1) assertTrue(input.contains("identical Minecraft BlockStates"));
                if (rejectedReviews.get() == 2) assertTrue(input.contains("Palette omitted requested tags: [wall_main]"));
                answer = rejectedReviews.get() == 1 ? "{\"palette\":{}}" : palette;
            } else if (system.contains("Procedural Voxel Architect")) {
                answer = "box(8, 2, 8, 14, 12, 14, 'wall_main');";
            } else {
                throw new AssertionError(system);
            }
            return CompletableFuture.completedFuture(reply(answer));
        };
        PonderCaptureCoordinator.CaptureGateway capture = (job, id, version, preset, focus, anchor, facing, terrain, blocks) ->
                CompletableFuture.completedFuture(new PonderCaptureCoordinator.CaptureResult(id, version, preset, 45f, 30f, 1f, "iVBORw0KGgo=", null));
        var orchestrator = new MasterArchitectOrchestrator(box, flat, model, capture,
                new MasterArchitectOrchestrator.Options(new AgentBudgetTracker.Config(24, 100_000, 30_000L, 1, 3, 1),
                        ModpackBlockMatcher.Scope.SURVIVAL, true, 500L, null), null);

        var result = orchestrator.run("Build a volcanic island", null);
        assertEquals(4, rejectedReviews.get(), "Initial review and three paint retries");
        assertEquals(List.of("volcano_landform"), result.acceptedModuleIds());
        assertTrue(result.pendingModulesWithReasons().isEmpty());
        assertFalse(result.stoppedByBudgetOrTimeout());
        assertTrue(result.compiledBlocks().containsKey(new BlockPos(8, 2, 8)));
        assertTrue(result.summary().contains("配色有保留意见"));
    }

    @Test
    void respectsGlobalBudgetAndDeliversConstructionOnCaptureTimeout() {
        SelectionBox box = new SelectionBox(BlockPos.ZERO, new BlockPos(31, 31, 31));
        TerrainSnapshot flat = TerrainSnapshot.synthetic(32, 32, 32, (x, z) -> 1);
        PonderCaptureCoordinator.CaptureGateway successCapture = (job, id, version, preset, focus, anchor, facing, terrain, blocks) ->
                CompletableFuture.completedFuture(new PonderCaptureCoordinator.CaptureResult(id, version, preset, 45f, 30f, 1f, "iVBORw0KGgo=", null));
        PonderCaptureCoordinator.CaptureGateway timeoutCapture = (job, id, version, preset, focus, anchor, facing, terrain, blocks) ->
                new CompletableFuture<>();

        MasterArchitectOrchestrator.LlmGateway twoModLlm = (msgs, userText, img, cb) -> {
            String sys = msgs.get(0).content();
            if (sys.contains("You are the SmartBuilder building agent")) {
                if (userText.contains("LAST TOOL RESULT: Accepted m1") && userText.contains("Ponder 截图失败")) {
                    assertTrue(userText.contains("Ponder 截图失败"));
                    assertNull(img);
                    return CompletableFuture.completedFuture(reply("{\"action\":\"terrain\",\"min_x\":4,\"max_x\":14,\"min_z\":4,\"max_z\":14}"));
                }
                String plan = """
                        {"title":"Budget Test","summary":"2 modules","global_style":"stone","modules":[
                          {"id":"m1","name":"M1","purpose":"base","bounds":{"min_x":4,"min_y":0,"min_z":4,"max_x":14,"max_y":8,"max_z":14},"depends_on":[],"input_anchors":[],"output_anchors":[],"terrain_constraint":{"support_mode":"flat_grounded","allow_floating":false,"require_ground_access":false}},
                          {"id":"m2","name":"M2","purpose":"tower","bounds":{"min_x":16,"min_y":0,"min_z":4,"max_x":26,"max_y":12,"max_z":14},"depends_on":["m1"],"input_anchors":[],"output_anchors":[],"terrain_constraint":{"support_mode":"flat_grounded","allow_floating":false,"require_ground_access":false}}
                        ]}
                        """;
                return CompletableFuture.completedFuture(reply(buildAction(plan, userText.contains("Accepted m1") ? 1 : 0)));
            }
            if (sys.contains("Procedural Voxel Architect")) {
                return CompletableFuture.completedFuture(new OpenAiArchitectClient.LlmCallResult(
                        "```js\nbox(6, 2, 6, 12, 2, 12, 'foundation');\n```", 100, 50, true, 5));
            }
            if (sys.contains("Visual Reviewer")) return CompletableFuture.completedFuture(reply("{\"verdict\":\"PASS\"}"));
            return CompletableFuture.completedFuture(new OpenAiArchitectClient.LlmCallResult(
                    "{\"palette\":{\"foundation\":{\"color\":\"#707478\",\"texture\":\"stone\",\"variation\":false}}}", 80, 40, true, 5));
        };

        MasterArchitectOrchestrator orchB = new MasterArchitectOrchestrator(
                box, flat, twoModLlm, successCapture,
                new MasterArchitectOrchestrator.Options(
                        new AgentBudgetTracker.Config(5, 100_000, 30_000L, 1, 1, 1),
                        ModpackBlockMatcher.Scope.SURVIVAL, true, 500L, null),
                null
        );
        MasterArchitectOrchestrator.MasterRunResult resB = orchB.run("2 modules", null);
        assertEquals(5, orchB.budget().getApiCallsUsed(), "Must strictly obey maxApiCalls=5");
        assertTrue(resB.stoppedByBudgetOrTimeout(), "Must report budget stop");
        assertEquals(List.of("m1"), resB.acceptedModuleIds(), "Already-accepted module m1 must be preserved on budget stop");
        assertTrue(resB.pendingModulesWithReasons().containsKey("m2"), "Unfinished module m2 must be listed with stop reason");
        assertFalse(resB.compiledBlocks().isEmpty(), "Accepted m1 compiled blocks must remain available for preview & blueprint");

        var orchC = new MasterArchitectOrchestrator(box, flat, twoModLlm, timeoutCapture,
                new MasterArchitectOrchestrator.Options(new AgentBudgetTracker.Config(4, 100_000, 30_000L, 1, 1, 1),
                        ModpackBlockMatcher.Scope.SURVIVAL, true, 100L, null), null);
        var resC = orchC.run("2 modules", null);
        assertEquals(4, orchC.budget().getApiCallsUsed(), "Capture failure must return to the planner before budget exhaustion");
        assertTrue(resC.summary().contains("Ponder 截图失败"));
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
    void repeatedRhinoLimitAllowsAnotherInPlaceRepairOfChangedDraft(@TempDir Path workspace) throws Exception {
        TerrainSnapshot terrain = TerrainSnapshot.synthetic(16, 16, 16, (x, z) -> 1);
        AtomicInteger repairs = new AtomicInteger();
        String plan = """
                {"title":"Script limit","global_style":"stone","modules":[
                  {"id":"landform","name":"Landform","purpose":"Fill terrain"}
                ]}
                """;
        MasterArchitectOrchestrator.LlmGateway llm = (messages, input, img, cb) -> {
            String system = messages.getFirst().content();
            if (system.contains("You are the SmartBuilder building agent")) {
                assertFalse(input.contains("Construction rejected"), input);
                return CompletableFuture.completedFuture(reply(input.contains("Accepted landform")
                        ? "{\"action\":\"finish\"}" : buildAction(plan, 0)));
            }
            if (system.contains("writing JavaScript")) {
                assertTrue(system.contains("fillColumn"));
                return CompletableFuture.completedFuture(reply("```js\nwhile (true) { var first = 1; }\n```"));
            }
            if (system.contains("editing a JavaScript candidate")) {
                int attempt = repairs.incrementAndGet();
                assertTrue(input.contains("safety instruction limit (100000000)"), input);
                assertTrue(input.contains("fillColumn"), input);
                assertTrue(input.contains(attempt == 1 ? "var first" : "var second"), input);
                String file = input.substring("SCRIPT REPAIR for ".length(), input.indexOf('\n'));
                String patch = attempt == 1 ? "while (true) { var second = 2; }" : "fillColumn(6, 6, 2, 6, 'rock');";
                return CompletableFuture.completedFuture(reply(AgentWorkspace.json(Map.of("action", "edit_script", "file", file,
                        "edits", List.of(Map.of("start_line", 1, "end_line", 1, "replace", patch))))));
            }
            return CompletableFuture.completedFuture(reply("{\"palette\":{\"rock\":{\"color\":\"#707478\",\"texture\":\"stone\"}}}"));
        };
        PonderCaptureCoordinator.CaptureGateway capture = (job, id, version, preset, focus, anchor, facing, includeTerrain, blocks) ->
                CompletableFuture.failedFuture(new AssertionError("Visual review is disabled"));
        var orchestrator = new MasterArchitectOrchestrator(terrain.innerBox(), terrain, llm, capture,
                new MasterArchitectOrchestrator.Options(new AgentBudgetTracker.Config(12, 100_000, 60_000L, 2, 1, 1),
                        ModpackBlockMatcher.Scope.SURVIVAL, false, 500L, null, workspace), null);
        var result = orchestrator.run("Build a small stone landform", null);
        assertEquals(2, repairs.get());
        assertEquals(List.of("landform"), result.acceptedModuleIds(), result.summary());
        assertEquals(5, result.compiledBlocks().size());
    }

    @Test
    void localRhinoErrorTriggersGeoRepairAndVisionReviewerCanActivelySteerPonderCamera(@TempDir Path workspace) throws Exception {
        String paddingLine = "// Pad the script to exercise paged reads.\n";
        String brokenLine = "undefinedHelperCall(1, 2, 3);";
        String fixedLine = "box(9, 2, 9, 17, 3, 17, 'foundation'); setAnchor('deck_front', 13, 4, 17, 'terrace', 'south');";
        SelectionBox box = new SelectionBox(new BlockPos(0, 64, 0), new BlockPos(31, 95, 31));
        TerrainSnapshot flat = TerrainSnapshot.synthetic(32, 32, 32, (x, z) -> 2);

        AtomicInteger scriptCalls = new AtomicInteger(0);
        AtomicInteger reviewCalls = new AtomicInteger(0);
        List<String> failedReviewPrompts = new ArrayList<>();
        List<String> capturedAngles = new ArrayList<>();

        MasterArchitectOrchestrator.LlmGateway mockLlm = (msgs, userText, img, cb) -> {
            String sys = msgs.get(0).content();
            if (sys.contains("You are the SmartBuilder building agent")) {
                if (userText.contains("Accepted terrace") || userText.contains("Attached Ponder view of accepted scene")) {
                    return CompletableFuture.completedFuture(reply("{\"action\":\"finish\"}"));
                }
                String plan = """
                        {
                          "title": "Camera & Repair Test",
                          "summary": "Verify local script repair + active camera steering",
                          "global_style": "stone",
                          "modules": [
                            {
                              "id": "terrace",
                              "name": "Terrace",
                              "purpose": "Low stone deck",
                              "bounds": {"min_x": 6, "min_y": 0, "min_z": 6, "max_x": 20, "max_y": 10, "max_z": 20},
                              "depends_on": [],
                              "input_anchors": [],
                              "output_anchors": [{"name": "deck_front", "x": 13, "y": 4, "z": 18, "role": "terrace", "facing": "south"}],
                              "terrain_constraint": {"support_mode": "flat_grounded", "allow_floating": false, "require_ground_access": false},
                              "camera_preset": "ENTRANCE_FRONT"
                            }
                          ]
                        }
                        """;
                return CompletableFuture.completedFuture(reply(buildAction(plan, 0)));
            }
            if (sys.contains("Procedural Voxel Architect")) {
                int c = scriptCalls.incrementAndGet();
                if (c == 1) {
                    // Attempt 1 intentionally throws a Rhino syntax/runtime error -> MUST trigger repair even with maxGeoRetries=1!
                    return CompletableFuture.completedFuture(new OpenAiArchitectClient.LlmCallResult(
                            "```js\n" + paddingLine.repeat(175) + brokenLine + "\n```", 100, 30, true, 5));
                }
                assertTrue(userText.contains("SCRIPT REPAIR"), userText);
                assertTrue(userText.contains("FILE: terrace-v33.js"), userText);
                if (c == 2) {
                    try (var savedDraft = Files.walk(workspace)) {
                        assertTrue(savedDraft.anyMatch(path -> path.getFileName().toString().equals("terrace-v33.js")));
                    } catch (java.io.IOException e) {
                        throw new AssertionError(e);
                    }
                    return CompletableFuture.completedFuture(reply("{\"action\":\"read_script\",\"file\":\"terrace-v33.js\",\"offset\":6000}"));
                }
                assertTrue(sys.contains("edit_script"), sys);
                assertTrue(userText.contains("offset=6000 | next_offset=-1"), userText);
                assertTrue(userText.contains("176 | " + brokenLine), userText);
                if (c > 3) assertTrue(userText.contains("Only the current candidate file is available: terrace-v33.js"), userText);
                String file = c == 3 ? "terrace-v32.js" : "terrace-v33.js";
                return CompletableFuture.completedFuture(reply(AgentWorkspace.json(Map.of("action", "edit_script", "file", file,
                        "edits", List.of(Map.of("start_line", 1, "end_line", 1, "replace", ""),
                                Map.of("start_line", 176, "end_line", 176, "replace", fixedLine))))));
            }
            if (sys.contains("Colorist")) {
                return CompletableFuture.completedFuture(new OpenAiArchitectClient.LlmCallResult(
                        "{\"palette\":{\"foundation\":{\"color\":\"#7A7D82\",\"texture\":\"stone\",\"variation\":false}}}",
                        80, 40, true, 5));
            }
            if (sys.contains("Visual Reviewer")) {
                assertEquals("FAKE_PNG_BASE64", img);
                if (failedReviewPrompts.size() < 2) {
                    failedReviewPrompts.add(userText);
                    return CompletableFuture.failedFuture(handshakeFailure());
                }
                int r = reviewCalls.incrementAndGet();
                if (r == 1) {
                    assertEquals(List.of(userText, userText), failedReviewPrompts);
                    assertEquals(1, capturedAngles.size(), "Reconnect should reuse the saved screenshot");
                    // Reviewer actively steers Ponder camera to BACK_OVERVIEW with custom yaw/pitch/zoom!
                    return CompletableFuture.completedFuture(new OpenAiArchitectClient.LlmCallResult(
                            "{\"verdict\":\"REQUEST_VIEW\",\"module_id\":\"terrace\",\"camera_preset\":\"BACK_OVERVIEW\",\"yaw\":210,\"pitch\":34,\"zoom\":1.15,\"issue\":\"Need rear view to verify back edge\",\"fix\":\"\"}",
                            150, 50, true, 5));
                }
                return CompletableFuture.completedFuture(new OpenAiArchitectClient.LlmCallResult(
                        "{\"verdict\":\"PASS\",\"module_id\":\"terrace\",\"issue\":\"\",\"fix\":\"\"}",
                        150, 30, true, 5));
            }
            return CompletableFuture.completedFuture(new OpenAiArchitectClient.LlmCallResult("{}", 10, 10, true, 1));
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
                        new AgentBudgetTracker.Config(15, 100_000, 60_000L, 1, 1, 1),
                        ModpackBlockMatcher.Scope.SURVIVAL, true, 2000L, null, workspace),
                null
        );

        MasterArchitectOrchestrator.MasterRunResult res = orch.run("Build a low stone terrace", null);
        assertEquals(4, scriptCalls.get(), "One generation, one page read, and one correction of a stale edit request");
        Path taskWorkspace = workspace.resolve(orch.taskId());
        assertEquals(paddingLine.repeat(175) + brokenLine, Files.readString(taskWorkspace.resolve("terrace-v33.js")));
        assertEquals(paddingLine.repeat(174) + fixedLine, Files.readString(taskWorkspace.resolve("terrace-v34.js")));
        assertTrue(res.callLog().stream().anyMatch(call -> call.stage().equals("VISUAL_REVIEW")),
                "A successfully edited file must reach the model for screenshot review");
        assertEquals(List.of("terrace"), res.acceptedModuleIds(), "Repaired module must commit after active camera re-angle PASS");
        assertTrue(capturedAngles.stream().anyMatch(s -> s.equals("terrace:BACK_OVERVIEW:210:34")),
                "Ponder camera must actively steer to Vision LLM's requested BACK_OVERVIEW yaw=210 pitch=34, got: " + capturedAngles);
    }
    @Test
    void islandEntranceNeedsAWalkableRouteFromADryBoatLanding() {
        int size = 16;
        SelectionBox box = new SelectionBox(BlockPos.ZERO, new BlockPos(15, 11, 15));
        int[][] ground = new int[size][size];
        int[][] water = new int[size][size];
        var surface = new TerrainSnapshot.SurfaceKind[size][size];
        for (int x = 0; x < size; x++) {
            java.util.Arrays.fill(water[x], 1);
            java.util.Arrays.fill(surface[x], TerrainSnapshot.SurfaceKind.WATER);
        }
        var terrain = new TerrainSnapshot(box, false, ground, water, surface, new boolean[size][size]);
        var store = new LayeredVoxelStore(terrain);
        var spec = new MasterPlan.ModuleSpec("island", "Island", "Test approach from sea", MasterPlan.siteBounds(box),
                List.of(), List.of(), List.of(), new MasterPlan.TerrainConstraint("flat_grounded", 2, 2, 4, 6, false, true),
                List.of(), "ENTRANCE_FRONT");
        var view = store.createReadOnlyUpstreamView(spec.id());
        String approach = "box(4,1,7,12,2,9,'rock'); setAnchor('cave_entry',12,3,8,'cave_entrance','west');";
        String landing = "setAnchor('harbor_shore',4,3,8,'dock_landing','west');";
        var noLanding = ModuleGeometryValidator.validate(spec, RhinoModuleExecutor.execute(approach, spec, box, view), box, view);
        assertEquals(0, noLanding.walkableTiles());
        assertTrue(noLanding.issues().stream().anyMatch(i -> i.message().contains("No usable start")));

        var connected = ModuleGeometryValidator.validate(spec, RhinoModuleExecutor.execute(approach + landing, spec, box, view), box, view);
        assertTrue(connected.passed(), () -> connected.toRepairPrompt(spec));
        assertTrue(connected.walkableTiles() > 0);

        String gap = "clear(8,1,7,9,3,9);";
        var disconnected = ModuleGeometryValidator.validate(spec,
                RhinoModuleExecutor.execute(approach + landing + gap, spec, box, view), box, view);
        assertTrue(disconnected.walkableTiles() > 0);
        assertTrue(disconnected.issues().stream().anyMatch(i -> i.code().equals("UNREACHABLE_ENTRANCE") && i.message().contains("cave_entry")));
        assertFalse(disconnected.issues().stream().anyMatch(i -> i.code().equals("UNREACHABLE_ENTRANCE") && i.message().contains("harbor_shore")));
    }

    private static String lineEdit(String file, int start, int end, String replace) {
        return AgentWorkspace.json(Map.of("action", "edit_script", "file", file,
                "edits", List.of(Map.of("start_line", start, "end_line", end, "replace", replace))));
    }

    @Test
    void hollowCircularHallIsNotCountedAsASolidPedestal() {
        SelectionBox box = new SelectionBox(BlockPos.ZERO, new BlockPos(47, 35, 47));
        TerrainSnapshot terrain = TerrainSnapshot.synthetic(48, 36, 48, (x, z) -> 16);
        var view = new LayeredVoxelStore(terrain).createReadOnlyUpstreamView("hall");
        var spec = new MasterPlan.ModuleSpec("hall", "Hall", "", MasterPlan.siteBounds(box),
                List.of(), List.of(), List.of(), new MasterPlan.TerrainConstraint(
                "sloped_terraced", 3, 3, 3, 6, false, false), List.of(), "OBLIQUE_OVERVIEW");
        String hall = """
                for (var x = 5; x <= 41; x++) for (var z = 5; z <= 41; z++) {
                    var dx = x - 23, dz = z - 23, r2 = dx*dx + dz*dz;
                    if (r2 > 18.5*18.5) continue;
                    box(x,17,z,x,19,z,'foundation');
                    if (r2 > 16*16) box(x,20,z,x,30,z,'stone_wall');
                }
                """;
        var report = ModuleGeometryValidator.validate(spec, RhinoModuleExecutor.execute(hall, spec, box, view), box, view);
        assertTrue(report.passed(), () -> report.toRepairPrompt(spec));
        var solid = ModuleGeometryValidator.validate(spec,
                RhinoModuleExecutor.execute("box(6,17,6,40,24,40,'stone');", spec, box, view), box, view);
        assertTrue(solid.issues().stream().anyMatch(issue -> issue.code().equals("EXPOSED_WALL_EXCEEDED")));
    }

    @Test
    void retriesOneEmptyModelResponseAndKeepsRawTerrainOutOfGameChat(@TempDir Path workspace) throws Exception {
        SelectionBox box = new SelectionBox(BlockPos.ZERO, new BlockPos(31, 15, 31));
        TerrainSnapshot terrain = TerrainSnapshot.synthetic(32, 16, 32, (x, z) -> 1);
        List<String> progress = new ArrayList<>();
        AtomicInteger decision = new AtomicInteger();
        AtomicInteger scripts = new AtomicInteger();
        MasterArchitectOrchestrator.LlmGateway model = (messages, input, image, callback) -> {
            String system = messages.getFirst().content();
            if (system.contains("SmartBuilder building agent")) {
                String action = switch (decision.incrementAndGet()) {
                    case 1 -> "{\"action\":\"terrain\",\"min_x\":0,\"max_x\":24,\"min_z\":0,\"max_z\":24}";
                    case 2 -> {
                        assertTrue(input.contains("sampled_ground_y_grid"));
                        yield "{\"action\":\"build\",\"step\":{\"id\":\"court\"}}";
                    }
                    case 3 -> "{\"action\":\"finish\"}";
                    default -> throw new AssertionError(input);
                };
                return CompletableFuture.completedFuture(reply(action));
            }
            if (system.contains("Procedural Voxel Architect")) {
                if (scripts.incrementAndGet() == 1) {
                    return CompletableFuture.failedFuture(new OpenAiArchitectClient.EmptyModelResponseException(
                            "stop", 569, new OpenAiArchitectClient.LlmCallResult("", 100, 70, true, 5)));
                }
                assertTrue(input.contains("The previous response had no final output."));
                return CompletableFuture.completedFuture(reply("box(8,2,8,12,2,12,'foundation');"));
            }
            return CompletableFuture.completedFuture(reply("{\"palette\":{\"foundation\":{\"color\":\"#707478\",\"texture\":\"stone\"}}}"));
        };
        var orchestrator = new MasterArchitectOrchestrator(box, terrain, model,
                (task, step, version, preset, focus, anchor, facing, surroundings, blocks) -> {
                    throw new AssertionError("Disabled vision");
                }, new MasterArchitectOrchestrator.Options(new AgentBudgetTracker.Config(6, 150_000, 30_000L, 0, 0, 1),
                ModpackBlockMatcher.Scope.ALL_VANILLA, false, 1000, null, workspace), progress::add);
        var result = orchestrator.run("Build nearby courtyard", null);
        assertEquals(List.of("court"), result.acceptedModuleIds(), result.summary());
        assertEquals(2, scripts.get());
        var firstFailure = result.callLog().stream().filter(call -> call.stage().equals("SCRIPT_ERR")).findFirst().orElseThrow();
        assertEquals(70, firstFailure.completionTokens());
        assertTrue(progress.stream().anyMatch(text -> text.contains("已踏勘 X 0 至 24")));
        assertTrue(progress.stream().noneMatch(text -> text.contains("region_x") || text.contains("sampled_ground_y_grid")));
        assertTrue(Files.readString(workspace.resolve(result.taskId()).resolve("turn-001-result.txt")).contains("sampled_ground_y_grid"));
    }

    @Test
    void visualReviewRequiresAnExplicitPass() {
        assertEquals("UNVERIFIED", MasterArchitectOrchestrator.parseVisualReviewVerdict("{}", "road").verdict());
        assertEquals("UNVERIFIED", MasterArchitectOrchestrator.parseVisualReviewVerdict("image unavailable", "road").verdict());
        assertEquals("PASS", MasterArchitectOrchestrator.parseVisualReviewVerdict("{\"verdict\":\"PASS\"}", "road").verdict());
    }

    @Test
    void buildsAndRevisesAcrossTheSharedSiteUsingDeclaredConnections(@TempDir Path workspace) throws Exception {
        SelectionBox box = new SelectionBox(BlockPos.ZERO, new BlockPos(31, 15, 31));
        TerrainSnapshot terrain = TerrainSnapshot.synthetic(32, 16, 32, (x, z) -> 1);
        AtomicInteger decision = new AtomicInteger();
        Set<String> taskIds = new HashSet<>();
        AtomicInteger terraceScripts = new AtomicInteger();
        List<Map<BlockPos, BlockState>> panoramas = new ArrayList<>();
        String terrace = """
                box(10, 2, 10, 20, 3, 19, 'foundation');
                box(10, 2, 20, 20, 2, 20, 'foundation');
                box(14, 3, 20, 16, 3, 20, 'foundation');
                setAnchor('terrace_entry', 15, 4, 20, 'walkway', 'south');
                """;
        MasterArchitectOrchestrator.LlmGateway model = (messages, input, image, progress) -> {
            String system = messages.getFirst().content();
            String output;
            if (system.contains("SmartBuilder building agent")) {
                taskIds.add(input.lines().findFirst().orElseThrow());
                output = switch (decision.incrementAndGet()) {
                    case 1 -> """
                            {"action":"terrain","min_x":6,"max_x":24,"min_z":6,"max_z":23,
                             "footprint_x":11,"footprint_z":11,
                             "plan":{"title":"Temple courtyard","layout":"Courtyard first, south-facing approach next."}}
                            """;
                    case 2 -> {
                        assertTrue(input.contains("PLACEMENT CANDIDATES"));
                        yield """
                                {"action":"build","step":{"id":"terrace","purpose":"courtyard",
                                 "output_anchors":[{"name":"terrace_entry","x":15,"y":3,"z":20,"role":"walkway"}]}}
                                """;
                    }
                    case 3 -> {
                        assertTrue(input.contains("Accepted terrace"));
                        assertTrue(input.contains("\"terrace_entry\":{\"name\":\"terrace_entry\",\"x\":15,\"y\":4,\"z\":20"), input);
                        yield """
                                {"action":"build","instructions":"Bring the approach to actual foot Y 4.",
                                 "module":{"id":"road","purpose":"south approach","depends_on":["terrace"],
                                 "input_anchors":["terrace_entry"],
                                 "bounds":{"min_x":0,"min_y":-7,"min_z":0,"max_x":1,"max_y":0,"max_z":1},
                                 "output_anchors":[{"name":"road_top","x":15,"y":4,"z":21,"role":"road"}]}}
                                """;
                    }
                    case 4 -> {
                        assertTrue(input.contains("\"id\":\"road\""));
                        yield """
                                {"action":"revise","step_id":"terrace","instructions":"Extend the courtyard west and add a low parapet while preserving the floor and exit."}
                                """;
                    }
                    case 5 -> "{\"action\":\"finish\"}";
                    case 6 -> {
                        assertNotNull(image, "Finish must receive the panorama of the final composite");
                        assertTrue(input.contains("Attached Ponder view of accepted scene v3"));
                        yield "{\"action\":\"finish\",\"summary\":\"Courtyard and approach ready\"}";
                    }
                    default -> throw new AssertionError("Unexpected decision: " + input);
                };
            } else if (system.contains("Procedural Voxel Architect")) {
                assertTrue(system.contains("X in [0..31], Y in [0..15], Z in [0..31]"));
                if (input.contains("CURRENT MODULE: id=road")) {
                    assertTrue(input.contains("footY=4"), input);
                    output = """
                            var a = anchor('terrace_entry');
                            var edge = acceptedAt(a.x, a.y - 1, a.z);
                            if (!edge || edge.shape !== 'block' || edge.tag !== 'foundation') throw Error('missing accepted edge');
                            box(14, 2, 21, 16, a.y - 1, 21, 'foundation');
                            box(14, 2, 22, 16, 2, 23, 'foundation');
                            """;
                } else {
                    output = switch (terraceScripts.incrementAndGet()) {
                        case 1 -> terrace;
                        case 2 -> terrace + "box(8, 2, 10, 9, 3, 19, 'foundation'); box(10, 4, 10, 10, 4, 16, 'parapet');";
                        default -> throw new AssertionError("Unexpected terrace script");
                    };
                }
            } else if (system.contains("Architectural Colorist")) {
                output = "{\"palette\":{\"foundation\":{\"color\":\"#707478\",\"texture\":\"stone\",\"variation\":false}}}";
            } else if (system.contains("Visual Reviewer")) {
                output = "{\"verdict\":\"PASS\"}";
            } else {
                throw new AssertionError(system);
            }
            return CompletableFuture.completedFuture(reply(output));
        };
        PonderCaptureCoordinator.CaptureGateway capture = (job, id, version, preset, focus, anchor, facing, surroundings, blocks) -> {
            if (preset == PonderCaptureCoordinator.CameraPreset.FULL_PANORAMA) panoramas.add(Map.copyOf(blocks));
            return CompletableFuture.completedFuture(new PonderCaptureCoordinator.CaptureResult(
                    id, version, preset, 45f, 30f, 1f, "iVBORw0KGgo=", null));
        };
        MasterArchitectOrchestrator orchestrator = new MasterArchitectOrchestrator(box, terrain, model, capture,
                new MasterArchitectOrchestrator.Options(new AgentBudgetTracker.Config(24, 150_000, 30_000L, 0, 0, 1),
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
