package com.smartbuilder.ai.master;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.smartbuilder.ai.ModpackBlockMatcher;
import com.smartbuilder.ai.OpenAiArchitectClient;
import com.smartbuilder.ai.VoxelScriptEngine.BlockShape;
import com.smartbuilder.ai.VoxelScriptEngine.TaggedVoxel;
import com.smartbuilder.data.SelectionBox;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.level.block.state.properties.Half;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.function.BiFunction;

import static org.junit.jupiter.api.Assertions.*;

class MasterProjectArchiveTest {
    private static final String PNG = "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+jX1sAAAAASUVORK5CYII=";
    private static final String PALETTE = "{\"palette\":{\"foundation\":{\"color\":\"#707478\",\"texture\":\"stone\"}}}";
    private static final BlockPos ORIGIN = new BlockPos(226, 64, -479);
    private static final SelectionBox BOX = new SelectionBox(ORIGIN, ORIGIN.offset(31, 15, 31));
    private static final MasterProjectArchive.Site SITE = new MasterProjectArchive.Site("save:test", "minecraft:overworld", BOX, BOX, true);

    @Test
    void restoresProjectAndUsesFilesAndCameraToExtendAndReviseAcrossRuns(@TempDir Path work) throws Exception {
        MasterProjectArchive archive = new MasterProjectArchive(work.resolve("projects"), SITE);
        String projectId = MasterProjectArchive.newProjectId();
        var camera = new MockCamera();
        var first = run(work, archive, null, projectId, camera, true, "Build a village", input -> {
            assertTrue(input.contains("PROJECT CONVERSATION: " + projectId));
        }, "box(4,2,4,8,2,8,'foundation');", List.of(
                """
                {"action":"build","plan":{"title":"Hillside village","layout":"Courtyard then main hall"},
                 "step":{"id":"courtyard","output_anchors":[{"name":"court_east","x":8,"y":3,"z":6,"role":"walkway"}]}}
                """,
                "{\"action\":\"finish\"}", "{\"action\":\"finish\",\"summary\":\"Courtyard ready\"}"));
        var savedScene = JsonParser.parseString(Files.readString(work.resolve(first.taskId()).resolve("accepted-scene.json"))).getAsJsonObject();
        assertEquals(226, savedScene.getAsJsonArray("origin").get(0).getAsInt());
        assertTrue(savedScene.getAsJsonArray("blocks").asList().stream().anyMatch(row -> row.getAsJsonArray().get(0).getAsInt() == 4));

        var original = new MasterProjectArchive(work.resolve("projects"), SITE).load();
        assertNotNull(original);
        assertEquals(projectId, original.projectId());
        assertEquals("Courtyard then main hall", original.manifest().layout());
        assertEquals(new BlockPos(8, 3, 6), original.layers().get("courtyard").measuredAnchors().get("court_east").toLocalPos());
        assertTrue(original.manifest().shots().stream().anyMatch(shot -> shot.stepId().equals("courtyard")));
        var stepFile = original.manifest().activeLayers().getFirst();
        String stepPrefix = "steps/courtyard/" + stepFile.artifactId() + "/";
        String captureFile = "captures/" + original.manifest().shots().getFirst().id() + ".png";
        var observations = new ArrayDeque<BiFunction<String, String, String>>();
        observations.add((input, image) -> {
            assertTrue(input.contains("ORIGINAL BRIEF:\nBuild a village"), input);
            assertTrue(input.contains("ACCEPTED SCENE (version 1)"), input);
            assertTrue(input.contains("Courtyard ready"), input);
            assertTrue(input.contains("court_east"), input);
            return action("list_files", "directory", "steps/courtyard");
        });
        observations.add((input, image) -> {
            String directory = stepPrefix.substring(0, stepPrefix.length() - 1);
            assertTrue(input.contains(directory), input);
            return action("list_files", "directory", directory);
        });
        observations.add((input, image) -> {
            assertTrue(input.contains(stepPrefix + "script.js"), input);
            return action("read_file", "path", stepPrefix + "script.js");
        });
        observations.add((input, image) -> {
            assertTrue(input.contains("box(4,2,4,8,2,8,'foundation')"), input);
            return action("read_file", "path", stepPrefix + "blocks.json");
        });
        observations.add((input, image) -> {
            assertTrue(input.contains("next_offset"), input);
            assertTrue(input.contains("minecraft:"), input);
            return action("list_files", "directory", "captures");
        });
        observations.add((input, image) -> {
            assertTrue(input.contains(captureFile), input);
            return action("read_file", "path", captureFile);
        });
        observations.add((input, image) -> {
            assertEquals(PNG, image);
            return "{\"action\":\"view\",\"step_id\":\"courtyard\",\"camera_preset\":\"BACK_OVERVIEW\",\"yaw\":210,\"pitch\":32,\"zoom\":1.2}";
        });
        observations.add((input, image) -> {
            assertEquals(PNG, image);
            assertTrue(input.contains("actual yaw=210.0 pitch=32.0 zoom=1.2"), input);
            return """
                    {"action":"build","step":{"id":"hall","depends_on":["courtyard"],"input_anchors":["court_east"]}}
                    """;
        });
        observations.add((input, image) -> "{\"action\":\"finish\",\"summary\":\"The hall is ready\"}");
        var second = new MasterArchitectOrchestrator(BOX, original.terrain(), (messages, input, image, progress) -> {
            String system = messages.getFirst().content();
            String output;
            if (system.contains("SmartBuilder building agent")) {
                assertTrue(input.contains("PROJECT CONVERSATION: " + projectId), input);
                output = observations.removeFirst().apply(input, image);
            } else if (system.contains("Procedural Voxel Architect")) {
                assertTrue(input.contains("footY=3"), input);
                output = "box(9,2,4,14,2,8,'foundation'); block(14,3,4,'foundation');";
            } else {
                assertTrue(system.contains("Colorist"));
                output = PALETTE;
            }
            return reply(output);
        }, camera, options(work, false), null, archive, original, projectId).run("Add a hall east of the courtyard", null);
        assertNotEquals(first.taskId(), second.taskId());
        assertTrue(observations.isEmpty());
        assertEquals(List.of("courtyard", "hall"), second.acceptedModuleIds(), second.summary());
        assertTrue(BOX.containsBox(camera.lastFocus));
        var extended = archive.load();
        assertEquals(original.layers().get("courtyard"), extended.layers().get("courtyard"));
        assertEquals(stepFile, extended.manifest().activeLayers().getFirst());
        assertEquals(3, extended.manifest().shots().size());
        assertTrue(extended.manifest().shots().stream().anyMatch(shot -> shot.yaw() == 210f && shot.sceneVersion() == 1));

        var third = run(work, archive, extended, projectId, camera, false, "Shorten the hall", input -> {
            assertTrue(input.contains("The hall is ready"), input);
        }, "box(9,2,4,12,2,8,'foundation');", List.of(
                "{\"action\":\"revise\",\"step_id\":\"hall\",\"instructions\":\"Remove the east extension\"}",
                "{\"action\":\"finish\"}"));
        var edited = archive.load();
        assertEquals(List.of("courtyard", "hall"), third.acceptedModuleIds(), third.summary());
        assertEquals(original.layers().get("courtyard"), edited.layers().get("courtyard"));
        assertTrue(edited.layers().get("hall").version() > extended.layers().get("hall").version());
        assertFalse(third.compiledBlocks().containsKey(new BlockPos(14, 3, 4)));
        assertEquals(3, edited.manifest().layerHistory().size());
        assertThrows(IllegalArgumentException.class, () -> archive.readFile(edited.manifest(), "../current.json", 0));
        assertThrows(IllegalArgumentException.class, () -> archive.listFiles(edited.manifest(), "../../work", 0));

        var rejected = run(work, archive, edited, projectId, camera, false, "Move the hall", input -> {},
                "box(9,10,4,12,10,8,'foundation');", List.of(
                "{\"action\":\"revise\",\"step_id\":\"hall\"}",
                "{\"action\":\"finish\",\"partial\":true,\"remaining\":\"Unsupported height\"}"));
        assertEquals(edited.checkpoint(), archive.load().checkpoint());
        assertEquals(third.compiledBlocks(), rejected.compiledBlocks());
        archive.moveHead(edited.checkpoint(), extended.checkpoint());
        assertEquals(second.compiledBlocks(), archive.load().restoreStore().compositeCompiledBlocks(false));
        assertThrows(IOException.class, () -> archive.moveHead(edited.checkpoint(), original.checkpoint()));
    }

    @Test
    void preservesBlockPropertiesAirLayerOrderAndTerrainAndRejectsCancelledPublish(@TempDir Path work) throws Exception {
        MasterProjectArchive archive = new MasterProjectArchive(work, SITE);
        String id = MasterProjectArchive.newProjectId();
        var terrain = terrain();
        terrain.markReserved(2, 3);
        var stairPos = new BlockPos(1, 3, 2);
        var cutPos = new BlockPos(2, 3, 2);
        BlockState stairs = Blocks.STONE_BRICK_STAIRS.defaultBlockState()
                .setValue(BlockStateProperties.HORIZONTAL_FACING, Direction.WEST)
                .setValue(BlockStateProperties.HALF, Half.TOP)
                .setValue(BlockStateProperties.WATERLOGGED, true);
        var lower = new LayeredVoxelStore.ModuleLayer("lower", 2, "lower script", Map.of(
                stairPos, new TaggedVoxel(BlockShape.STAIRS, "stone", Direction.WEST, null, true, false),
                cutPos, new TaggedVoxel(BlockShape.BLOCK, "stone", null, null, false, false)), Map.of(), Map.of(),
                Map.of(stairPos, stairs, cutPos, Blocks.STONE.defaultBlockState()), 100, 200);
        var upper = new LayeredVoxelStore.ModuleLayer("upper", 3, "upper script", Map.of(
                cutPos, new TaggedVoxel(BlockShape.AIR, "air", null, null, false, false)), Map.of(), Map.of(),
                Map.of(cutPos, Blocks.AIR.defaultBlockState()), 300, 400);
        var layers = List.of(archive.writeLayer(id, lower), archive.writeLayer(id, upper));
        var manifest = MasterProjectArchive.manifest(id, 2, SITE, "Demo", new MasterPlan(1, "Test", "", "", Map.of(), List.of()),
                "Layout", Map.of(), Map.of(), Map.of(), Map.of(), Map.of(), layers, layers, List.of(), List.of(), "Demo");
        assertThrows(IOException.class, () -> archive.save(null, manifest, terrain, () -> false));
        assertNull(archive.load());
        var head = archive.save(null, manifest, terrain, () -> true);
        var loaded = archive.load();
        assertEquals(head, loaded.checkpoint());
        assertEquals(BOX, loaded.terrain().innerBox());
        assertTrue(loaded.terrain().isReserved(2, 3));
        assertEquals(List.of(lower, upper), List.copyOf(loaded.layers().values()));
        var store = loaded.restoreStore();
        assertSame(stairs, store.compositeCompiledBlocks(false).get(stairPos));
        assertTrue(store.compositeCompiledBlocks(false).get(cutPos).isAir());
        assertFalse(store.compositeCompiledBlocks(false).containsKey(ORIGIN.offset(stairPos)));
        store.removeAcceptedLayer("upper");
        assertSame(Blocks.STONE.defaultBlockState(), store.compositeCompiledBlocks(false).get(cutPos));
        assertNull(new MasterProjectArchive(work, new MasterProjectArchive.Site("save:other", SITE.dimension(), BOX, BOX, true)).load());
        assertNull(new MasterProjectArchive(work, new MasterProjectArchive.Site(SITE.worldId(), "minecraft:the_nether", BOX, BOX, true)).load());
    }

    @Test
    void laterGeometryVersionCanRequestMoreViewsWithoutACombinedLoopLimit(@TempDir Path work) {
        var camera = new MockCamera();
        var decisions = new ArrayDeque<>(List.of(
                "{\"action\":\"build\",\"step\":{\"id\":\"island\"}}", "{\"action\":\"finish\"}", "{\"action\":\"finish\"}"));
        var views = new java.util.concurrent.atomic.AtomicInteger();
        var repairs = new java.util.concurrent.atomic.AtomicInteger();
        var result = new MasterArchitectOrchestrator(BOX, terrain(), (messages, input, image, progress) -> {
            String system = messages.getFirst().content();
            if (system.contains("SmartBuilder building agent")) return reply(decisions.removeFirst());
            if (system.contains("editing a JavaScript candidate")) {
                return repair(input, "box(4,2,4,%d,2,8,'foundation');".formatted(8 + repairs.incrementAndGet()));
            }
            if (system.contains("writing JavaScript")) return reply("box(4,2,4,8,2,8,'foundation');");
            if (system.contains("Colorist")) return reply(PALETTE);
            if (system.contains("Visual Reviewer")) {
                int view = views.incrementAndGet();
                if (view == 11) return reply("{\"verdict\":\"PASS\"}");
                if (view % 3 == 0) return reply("{\"verdict\":\"GEOMETRY_ISSUE\",\"issue\":\"Widen this bank\"}");
                return reply(AgentWorkspace.json(Map.of("verdict", "REQUEST_VIEW", "camera_preset", "TOP_DOWN", "yaw", view * 15)));
            }
            throw new AssertionError(system);
        }, camera, new MasterArchitectOrchestrator.Options(new AgentBudgetTracker.Config(30, 200_000, 30_000, 3, 0, 1),
                ModpackBlockMatcher.Scope.ALL_VANILLA, true, 1000, null, work), null).run("Build an island", null);
        assertEquals(List.of("island"), result.acceptedModuleIds(), result.summary());
        assertEquals(11, views.get());
        assertEquals(3, repairs.get());
        assertTrue(result.compiledBlocks().containsKey(new BlockPos(11, 2, 5)));
    }

    @Test
    void retainsFirstDraftWhenBudgetRunsOutAndPatchesItAfterReload(@TempDir Path work) throws Exception {
        var archive = new MasterProjectArchive(work.resolve("projects"), SITE);
        var camera = new MockCamera();
        String id = MasterProjectArchive.newProjectId();
        var first = new MasterArchitectOrchestrator(BOX, terrain(), (messages, input, image, progress) -> {
            String system = messages.getFirst().content();
            if (system.contains("SmartBuilder building agent")) return reply("{\"action\":\"build\",\"step\":{\"id\":\"island\"}}");
            if (system.contains("writing JavaScript")) return reply("box(4,2,4,8,2,8,'foundation');");
            if (system.contains("Colorist")) return reply(PALETTE);
            if (system.contains("Visual Reviewer")) return reply("{\"verdict\":\"REQUEST_VIEW\",\"camera_preset\":\"TOP_DOWN\"}");
            throw new AssertionError(system);
        }, camera, new MasterArchitectOrchestrator.Options(new AgentBudgetTracker.Config(4, 200_000, 30_000, 0, 0, 1),
                ModpackBlockMatcher.Scope.ALL_VANILLA, true, 1000, null, work), null, archive, null, id).run("Build an island", null);
        assertTrue(first.stoppedByBudgetOrTimeout());
        assertTrue(first.compiledBlocks().isEmpty(), "A draft is preview-only");
        assertTrue(camera.lastPreview.containsKey(new BlockPos(8, 2, 7)), first.summary());
        var prior = archive.load();
        assertNotNull(prior);
        assertEquals(0, prior.checkpoint().sceneVersion());
        assertTrue(prior.layers().isEmpty());
        var draft = prior.drafts().getFirst().layer();
        assertEquals("island", draft.moduleId());
        assertEquals(camera.lastPreview, draft.compiledBlocks());
        assertEquals(2, prior.manifest().shots().size());
        var ref = prior.manifest().drafts().getFirst().layer();
        String draftDirectory = "steps/island/" + ref.artifactId();
        assertTrue(archive.listFiles(prior.manifest(), draftDirectory, 0).contains("unaccepted draft"));
        assertTrue(archive.readFile(prior.manifest(), draftDirectory + "/script.js", 0).text().contains(draft.script()));

        var decisions = new ArrayDeque<>(List.of(
                "{\"action\":\"inspect\",\"step_id\":\"island\"}",
                "{\"action\":\"view\",\"step_id\":\"island\",\"camera_preset\":\"TOP_DOWN\"}",
                "{\"action\":\"revise\",\"step_id\":\"island\",\"instructions\":\"Widen the bank\"}",
                "{\"action\":\"finish\"}", "{\"action\":\"finish\"}"));
        var second = new MasterArchitectOrchestrator(BOX, prior.terrain(), (messages, input, image, progress) -> {
            String system = messages.getFirst().content();
            if (system.contains("SmartBuilder building agent")) {
                assertTrue(input.contains("PROJECT CONVERSATION: " + id), input);
                if (decisions.size() == 4) assertTrue(input.contains("UNACCEPTED DRAFT island v" + draft.version()), input);
                if (decisions.size() == 3) assertEquals(PNG, image);
                return reply(decisions.removeFirst());
            }
            if (system.contains("editing a JavaScript candidate")) {
                assertTrue(input.contains(draft.script()), input);
                return repair(input, "box(4,2,4,9,2,8,'foundation');");
            }
            if (system.contains("Colorist")) return reply(PALETTE);
            if (system.contains("Visual Reviewer")) return reply("{\"verdict\":\"PASS\"}");
            throw new AssertionError("Unexpected generation from scratch: " + system);
        }, camera, options(work, true), null, archive, prior, id).run("Widen the draft bank", null);
        assertEquals(List.of("island"), second.acceptedModuleIds(), second.summary());
        assertTrue(second.compiledBlocks().containsKey(new BlockPos(9, 2, 7)));
        assertTrue(archive.load().drafts().isEmpty());
    }

    @Test
    void keepsAcceptedRevisionAvailableWhileDraftAwaitsReview(@TempDir Path work) throws Exception {
        var archive = new MasterProjectArchive(work.resolve("projects"), SITE);
        var camera = new MockCamera();
        String id = MasterProjectArchive.newProjectId();
        var first = run(work, archive, null, id, camera, false, "Build a terrace", input -> {},
                "box(4,2,4,8,2,8,'foundation');", List.of("{\"action\":\"build\",\"step\":{\"id\":\"terrace\"}}", "{\"action\":\"finish\"}"));
        var prior = archive.load();
        camera.failCapture = true;
        var actions = new ArrayDeque<>(List.of(
                "{\"action\":\"revise\",\"step_id\":\"terrace\",\"instructions\":\"Add an east extension\"}",
                "{\"action\":\"finish\",\"partial\":true}", "{\"action\":\"finish\",\"partial\":true}"));
        var second = new MasterArchitectOrchestrator(BOX, prior.terrain(), (messages, input, image, progress) -> {
            String system = messages.getFirst().content();
            if (system.contains("SmartBuilder building agent")) return reply(actions.removeFirst());
            if (system.contains("writing JavaScript")) return reply("box(4,2,4,12,2,8,'foundation');");
            if (system.contains("Colorist")) return reply(PALETTE);
            throw new AssertionError(system);
        }, camera, options(work, true), null, archive, prior, id).run("Extend the terrace", null);
        var saved = archive.load();
        assertEquals(first.compiledBlocks(), second.compiledBlocks());
        assertEquals(prior.layers(), saved.layers());
        assertEquals(prior.checkpoint().sceneVersion(), saved.checkpoint().sceneVersion());
        var extended = new BlockPos(12, 2, 7);
        assertTrue(camera.lastPreview.containsKey(extended));
        assertTrue(saved.drafts().getFirst().layer().compiledBlocks().containsKey(extended));
        assertFalse(saved.restoreStore().compositeCompiledBlocks(false).containsKey(extended));

        camera.failCapture = false;
        var review = new ArrayDeque<>(List.of("{\"action\":\"review\",\"step_id\":\"terrace\",\"camera_preset\":\"TOP_DOWN\"}",
                "{\"action\":\"finish\"}", "{\"action\":\"finish\"}"));
        var reviewed = new MasterArchitectOrchestrator(BOX, saved.terrain(), (messages, input, image, progress) -> {
            String system = messages.getFirst().content();
            if (system.contains("SmartBuilder building agent")) return reply(review.removeFirst());
            if (system.contains("Visual Reviewer")) return reply("{\"verdict\":\"PASS\"}");
            throw new AssertionError("Review should reuse the saved blocks: " + system);
        }, camera, options(work, true), null, archive, saved, id).run("Review the saved revision", null);
        assertTrue(reviewed.compiledBlocks().containsKey(extended), reviewed.summary());
        assertTrue(archive.load().drafts().isEmpty());
    }

    private static CompletableFuture<OpenAiArchitectClient.LlmCallResult> repair(String input, String patch) {
        String file = input.substring("SCRIPT REPAIR for ".length(), input.indexOf('\n'));
        return reply(AgentWorkspace.json(Map.of("action", "edit_script", "file", file,
                "edits", List.of(Map.of("start_line", 1, "end_line", 1, "replace", patch)))));
    }

    private static TerrainSnapshot terrain() {
        var ground = new int[32][32];
        var water = new int[32][32];
        var surfaces = new TerrainSnapshot.SurfaceKind[32][32];
        for (int x = 0; x < 32; x++) {
            java.util.Arrays.fill(ground[x], 1);
            java.util.Arrays.fill(water[x], TerrainSnapshot.NO_KNOWN_SUPPORT);
            java.util.Arrays.fill(surfaces[x], TerrainSnapshot.SurfaceKind.GRASS);
        }
        return new TerrainSnapshot(BOX, true, ground, water, surfaces, new boolean[32][32]);
    }

    private static MasterArchitectOrchestrator.Options options(Path work, boolean visual) {
        return new MasterArchitectOrchestrator.Options(new AgentBudgetTracker.Config(25, 200_000, 30_000, 0, 0, 1),
                ModpackBlockMatcher.Scope.ALL_VANILLA, visual, 1000, null, work);
    }

    private static MasterArchitectOrchestrator.MasterRunResult run(Path work, MasterProjectArchive archive,
            MasterProjectArchive.Snapshot prior, String id, MockCamera camera, boolean visual, String request,
            java.util.function.Consumer<String> plannerCheck, String script, List<String> actions) {
        var queue = new ArrayDeque<>(actions);
        var result = new MasterArchitectOrchestrator(BOX, prior == null ? terrain() : prior.terrain(), (messages, input, image, progress) -> {
            String system = messages.getFirst().content();
            if (system.contains("SmartBuilder building agent")) {
                plannerCheck.accept(input);
                return reply(queue.removeFirst());
            }
            if (system.contains("Procedural Voxel Architect")) return reply(script);
            if (system.contains("Colorist")) return reply(PALETTE);
            if (system.contains("Visual Reviewer")) return reply("{\"verdict\":\"PASS\"}");
            throw new AssertionError(system);
        }, camera, options(work, visual), null, archive, prior, id).run(request, null);
        assertTrue(queue.isEmpty(), result.summary());
        return result;
    }

    private static CompletableFuture<OpenAiArchitectClient.LlmCallResult> reply(String content) {
        return CompletableFuture.completedFuture(new OpenAiArchitectClient.LlmCallResult(content, 100, 50, true, 5));
    }

    private static String action(String name, String key, String value) {
        JsonObject json = new JsonObject();
        json.addProperty("action", name);
        json.addProperty(key, value);
        return json.toString();
    }

    private static final class MockCamera implements PonderCaptureCoordinator.CaptureGateway {
        private SelectionBox lastFocus;
        private boolean failCapture;
        private Map<BlockPos, BlockState> lastPreview = Map.of();

        @Override
        public void publishLivePreview(String label, Map<BlockPos, BlockState> blocks,
                                       com.smartbuilder.ai.VoxelScriptEngine.ScriptResult voxels,
                                       Map<String, com.smartbuilder.ai.BlueprintDslCompiler.PaletteEntry> palette) {
            lastPreview = Map.copyOf(blocks);
        }

        @Override
        public CompletableFuture<PonderCaptureCoordinator.CaptureResult> capture(String task, String step, int version,
                PonderCaptureCoordinator.CameraPreset preset, SelectionBox focus, BlockPos anchor, String facing,
                boolean includeTerrain, Map<BlockPos, BlockState> blocks) {
            return captureWithOverrides(task, step, version, preset, focus, anchor, facing, includeTerrain, blocks, null, null, null);
        }

        @Override
        public CompletableFuture<PonderCaptureCoordinator.CaptureResult> captureWithOverrides(String task, String step, int version,
                PonderCaptureCoordinator.CameraPreset preset, SelectionBox focus, BlockPos anchor, String facing,
                boolean includeTerrain, Map<BlockPos, BlockState> blocks, Float yaw, Float pitch, Float zoom) {
            lastFocus = focus;
            var pose = PonderCaptureCoordinator.computePose(preset, focus, anchor, facing, yaw, pitch, zoom);
            return CompletableFuture.completedFuture(new PonderCaptureCoordinator.CaptureResult(
                    step, version, preset, pose.yaw(), pose.pitch(), pose.zoom(),
                    failCapture ? null : PNG, failCapture ? "Camera unavailable" : null));
        }
    }
}
