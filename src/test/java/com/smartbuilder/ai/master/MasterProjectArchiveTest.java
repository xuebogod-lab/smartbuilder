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
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.function.BiFunction;

import static org.junit.jupiter.api.Assertions.*;

class MasterProjectArchiveTest {
    @Test void furnitureLookupAndPlacementAgree() {
        var scope = ModpackBlockMatcher.Scope.ALL_VANILLA;
        for (String name : List.of("crafting_table", "furnace", "chest", "bookshelf", "red_bed", "smoker", "blast_furnace", "anvil")) {
            var request = new JsonObject();
            request.addProperty("query", name);
            for (String shape : List.of("BLOCK", "DECOR")) {
                request.addProperty("shape", shape);
                String page = ArchitectWorkshop.find(request, scope, java.util.Set.of());
                assertTrue(page.contains("decor(x,y,z,'" + name + "','north')"), page);
            }
            assertTrue(ArchitectWorkshop.find(request, ModpackBlockMatcher.Scope.ACQUIRED, java.util.Set.of()).contains("total=0"));
        }
        assertFalse(ModpackBlockMatcher.buildingMaterials(BlockShape.BLOCK, scope, java.util.Set.of()).contains(Blocks.FURNACE));
        assertThrows(IllegalArgumentException.class, () -> ModpackBlockMatcher.resolveDecorBlock("painting"));
        var shop = new ArchitectWorkshop();
        shop.bindings.put("room", Map.of("decor:furnace", "decor:furnace"));
        var plan = com.smartbuilder.ai.VoxelScriptEngine.execute("decor(3,1,3,'furnace','west'); bed(8,1,8,'east');", BOX, null);
        var paint = shop.paint("room", new JsonObject(), plan.voxels(), Map.of(), new java.util.HashMap<>(), scope, java.util.Set.of());
        assertTrue(paint.pins().isEmpty());
        assertFalse(paint.report().contains("Unavailable"), paint.report());
        assertTrue(paint.blocks().get(new BlockPos(3,1,3)).is(Blocks.FURNACE));
        assertTrue(paint.blocks().get(new BlockPos(9,1,8)).is(Blocks.RED_BED));
        assertThrows(IllegalArgumentException.class, () -> com.smartbuilder.ai.VoxelScriptEngine.execute("bed(0,1,0,'west');", BOX, null));
    }

    @Test void compareAndRestoreAcrossTurnsKeepsOtherLayersAndBindings(@TempDir Path work) throws Exception {
        var archive = new MasterProjectArchive(work.resolve("projects"), SITE);
        var id = MasterProjectArchive.newProjectId();
        run(work, archive, null, id, new MockCamera(), false, "Base", x -> {}, "", List.of("""
            {"action":"build","step":{"id":"hall"},"script":"decor(3,1,4,'furnace','west'); decor(7,1,4,'blue_bed','south'); set(1,1,1,'base');","exact":{"base":"minecraft:obsidian"}}
            """, """
            {"action":"build","step":{"id":"gate"},"script":"set(6,2,4,'stone');"}
            """, "{\"action\":\"finish\"}"));
        var initial = archive.load();
        var hall = initial.layers().get("hall");
        var foot = hall.compiledBlocks().get(new BlockPos(7,1,4));
        var head = hall.compiledBlocks().get(new BlockPos(7,1,5));
        assertTrue(foot.is(Blocks.BLUE_BED) && head.is(Blocks.BLUE_BED));
        assertEquals(Direction.SOUTH, head.getValue(BlockStateProperties.HORIZONTAL_FACING));
        assertEquals(net.minecraft.world.level.block.state.properties.BedPart.HEAD, head.getValue(BlockStateProperties.BED_PART));
        assertEquals(net.minecraft.world.level.block.state.properties.BedPart.FOOT, foot.getValue(BlockStateProperties.BED_PART));
        var spec = initial.manifest().specs().get("hall");
        var view = new LayeredVoxelStore(initial.terrain()).createReadOnlyUpstreamView("hall");
        for (String code : List.of("decor(0,1,0,'bed','west');", "decor(7,1,4,'bed','south');set(7,1,5,'stone');")) {
            assertThrows(IllegalArgumentException.class, () -> RhinoModuleExecutor.execute(code,
                    spec.withGeometry(MasterPlan.siteBounds(BOX), spec.terrainConstraint()), BOX, view));
        }
        run(work, archive, initial, id, new MockCamera(), false, "Remove", x -> {}, "", List.of("""
            {"action":"revise","step_id":"hall","script":"set(1,1,1,'base');","exact":{"base":"minecraft:stone"}}
            """, "{\"action\":\"finish\"}"));
        var second = archive.load();
        var text = new StringBuilder();
        run(work, archive, second, id, new MockCamera(), false, "Restore", text::append, "", List.of("""
            {"action":"versions","step_id":"hall"}
            """, """
            {"action":"compare_version","step_id":"hall","version":%d}
            """.formatted(hall.version()), """
            {"action":"restore_version","step_id":"hall","version":%d}
            """.formatted(hall.version()), "{\"action\":\"finish\"}"));
        assertTrue(text.toString().contains("versions=["), text.toString());
        assertTrue(text.toString().contains("minecraft:furnace=-1"), text.toString());
        var restored = archive.load();
        assertEquals(hall.compiledBlocks(), restored.layers().get("hall").compiledBlocks());
        assertEquals(hall.script(), restored.layers().get("hall").script());
        assertEquals(initial.manifest().bindings(), restored.manifest().bindings());
        assertEquals(initial.layers().get("gate").version(), restored.layers().get("gate").version());
        assertTrue(restored.layers().get("hall").version() > second.layers().get("hall").version());
        assertEquals(4, restored.manifest().layerHistory().size());
    }

    @Test void perspectiveAndCutawayUseLocalCoordinates(@TempDir Path work) throws Exception {
        var camera = new MockCamera();
        var feedback = new StringBuilder();
        var archive = new MasterProjectArchive(work, SITE);
        var result = run(work, archive, null, MasterProjectArchive.newProjectId(), camera,
                true, "Room", feedback::append, "", List.of("""
                {"action":"view","clip_above_y":4}
                """, """
                {"action":"build","step":{"id":"room"},"script":"set(4,3,5,'stone');","capture":false}
                """, """
                {"action":"view","position":[2,4,6],"look_at":[4,4,6],"include_terrain":false,"clip_above_y":5,"clip_min_x":2}
                """, """
                {"action":"finish","panorama":false,"partial":true,"remaining":"roof"}
                """));
        assertTrue(feedback.toString().contains("original world"));
        assertTrue(result.pendingModulesWithReasons().containsValue("roof"));
        assertTrue(result.summary().contains("部分完成"));
        var prior = archive.load();
        var finished = run(work, archive, prior, prior.projectId(), new MockCamera(), false, "Add roof", x -> {}, "", List.of("""
                {"action":"build","step":{"id":"roof"},"script":"set(4,4,5,'stone');"}
                """, "{\"action\":\"finish\"}"));
        assertTrue(finished.pendingModulesWithReasons().isEmpty());
        var view = camera.lastView;
        assertFalse(view.terrain());
        assertTrue(view.visible(ORIGIN.offset(2,5,4), ORIGIN));
        assertFalse(view.visible(ORIGIN.offset(2,6,4), ORIGIN));
        assertFalse(view.visible(ORIGIN.offset(1,5,4), ORIGIN));
        assertEquals(-1, view.rotation().transform(new org.joml.Vector3f(1,0,0)).z, 0.001);
        for (String invalid : List.of("{'position':[1,1,1]}", "{'clip_min_x':3,'clip_max_x':1}", "{'fov':180}"))
            assertThrows(IllegalArgumentException.class, () -> ReviewView.parse(JsonParser.parseString(invalid).getAsJsonObject()));
    }

    @Test void onlyIdenticalMaterialResultsAreAbbreviated() {
        var memory = new DirectorMemory();
        var query = new JsonObject();
        assertEquals("A", memory.materials(query,"A"));
        assertTrue(memory.materials(query,"A").contains("refresh:true"));
        assertEquals("B",memory.materials(query,"B"));
        query.addProperty("refresh", true);
        assertEquals("B",memory.materials(query,"B"));
    }

    @Test void legacyUndoFindsPreviousTranscriptWithoutUsingTimestamps(@TempDir Path work) throws Exception {
        var archive = new MasterProjectArchive(work, SITE);
        var id = MasterProjectArchive.newProjectId();
        run(work, archive, null, id, new MockCamera(), false, "tower", s -> {}, "", List.of(
                """
                {"action":"build","step":{"id":"tower"},"script":"set(4,2,4,'stone');"}
                """, "{\"action\":\"finish\",\"summary\":\"Built tower\"}"));
        var prior = archive.load();
        run(work, archive, prior, id, new MockCamera(), false, "gate", s -> {}, "", List.of(
                """
                {"action":"build","step":{"id":"gate"},"script":"set(7,2,7,'stone');"}
                """, "{\"action\":\"finish\",\"summary\":\"Built gate\"}"));
        var head = archive.readHead();
        var legacy = new MasterProjectArchive.Checkpoint(id, head.id(), head.sceneVersion());
        var restored = archive.loadPrevious(legacy);
        assertEquals(prior.layers().keySet(), restored.layers().keySet());
        assertEquals(prior.latestTurns(2), restored.latestTurns(2));
        assertEquals(head, archive.readHead());
    }

    @Test void rollbackRewindsEverySaveInOneTurnAndProtectsNewerWork(@TempDir Path work) throws Exception {
        var archive = new MasterProjectArchive(work, SITE);
        var id = MasterProjectArchive.newProjectId();
        var manifest = MasterProjectArchive.manifest(id, 1, SITE, "A", new MasterPlan(1, "A", "", "", Map.of(), List.of()),
                "Layout", Map.of(), Map.of(), Map.of(), Map.of(), Map.of(), List.of(), List.of(), List.of(), List.of(), "A");
        var first = archive.save(null, manifest, terrain(), () -> true);
        String turn = java.util.UUID.randomUUID().toString();
        var draft = archive.save(first, manifest, terrain(), () -> true, turn);
        var result = archive.save(draft, manifest, terrain(), () -> true, turn);
        var reopened = new MasterProjectArchive(work, SITE);
        assertEquals(first, reopened.loadPrevious(reopened.readHead()).checkpoint());
        assertNull(reopened.loadPrevious(first));
        archive.rollbackTurn(turn, first);
        assertEquals(first, archive.readHead());
        assertThrows(IOException.class, () -> archive.save(result, manifest, terrain(), () -> false, turn));
        var newer = archive.save(first, manifest, terrain(), () -> true);
        assertThrows(IOException.class, () -> archive.rollbackTurn(turn, first));
        assertEquals(newer, reopened.readHead());
    }

    @Test void longRequestAndManualImageReachAgentWithoutAutomaticReview(@TempDir Path work) throws Exception {
        String request = "仙山".repeat(3200) + "最后一座仙岛";
        var calls = new java.util.concurrent.atomic.AtomicInteger();
        var agent = new MasterArchitectOrchestrator(BOX, terrain(), (messages, input, image, progress) -> {
            if (calls.getAndIncrement() == 0) {
                assertTrue(input.contains(request));
                assertEquals(PNG, image);
            } else assertNull(image);
            return reply("{\"action\":\"finish\"}");
        }, new MockCamera(), options(work, false), null, null, null, MasterProjectArchive.newProjectId());
        agent.run(request, PNG);
        assertTrue(calls.get() > 0);
        assertEquals(request, Files.readString(work.resolve(agent.taskId()).resolve("request.txt")));
    }

    private static final String PNG = "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+jX1sAAAAASUVORK5CYII=";
    private static final String PALETTE = "{\"palette\":{\"foundation\":{\"color\":\"#707478\",\"texture\":\"stone\"}}}";
    private static final BlockPos ORIGIN = new BlockPos(226, 64, -479);
    private static final SelectionBox BOX = new SelectionBox(ORIGIN, ORIGIN.offset(31, 15, 31));
    private static final MasterProjectArchive.Site SITE = new MasterProjectArchive.Site("save:test", "minecraft:overworld", BOX, BOX, true);

    @Test
    void rotateGateWithUntaggedFenceAndScriptAnchorsDespitePartialStepMetadata(@TempDir Path work) throws Exception {
        var archive = new MasterProjectArchive(work.resolve("projects"), SITE);
        String id = MasterProjectArchive.newProjectId();
        var first = run(work, archive, null, id, new MockCamera(), false, "Gate", s -> {}, "", List.of(
                """
                {"action":"build","step":{"id":"gate","name":"Gate","output_anchors":[{"name":"south_dais","x":5,"y":3,"z":4}]},"script":"box(3,2,4,7,2,4,'stone');"}
                """, """
                {"action":"build","step":{"id":"path","depends_on":["gate"],"input_anchors":["south_dais"]},"script":"set(5,2,5,'path');"}
                """, "{\"action\":\"finish\"}"));
        assertEquals(2, first.acceptedModuleIds().size());
        var result = run(work, archive, archive.load(), id, new MockCamera(), false, "Rotate it", input -> {
            if (input.contains("Restored the project")) assertTrue(input.contains("1 | box(3,2,4"), input);
        }, "", List.of("""
                {"action":"revise","step_id":"gate","step":{"id":"gate","purpose":"Rotate"},"exact":{"stone":"minecraft:obsidian"}}
                ```
                box(4,2,2,4,2,12,'stone');
                setAnchor('south_dais',4,3,12,'walkable','south');
                setAnchor('west_dais',4,3,6,'walkable','west');
                ```
                """, "{\"action\":\"finish\"}"));
        assertEquals(2, result.callLog().size());
        assertEquals(12, archive.load().layers().get("gate").measuredAnchors().get("south_dais").z());
        assertEquals("Gate", archive.load().manifest().specs().get("gate").name());
        assertEquals(2, archive.load().manifest().specs().get("gate").outputAnchors().size());
        assertFalse(result.compiledBlocks().containsKey(new BlockPos(7, 2, 4)));
    }

    @Test
    void groupedRevisionsStayPrivateUntilBothScriptsSucceed(@TempDir Path work) throws Exception {
        var archive = new MasterProjectArchive(work.resolve("projects"), SITE);
        String id = MasterProjectArchive.newProjectId();
        var result = run(work, archive, null, id, new MockCamera(), false, "Move connected parts", input -> {
            if (input.contains("Scene unchanged")) assertTrue(input.contains("ACCEPTED SCENE (version 2)"), input);
        }, "", List.of("""
                {"action":"build","step":{"id":"gate"},"script":"set(1,2,2,'gate');"}
                """, """
                {"action":"build","step":{"id":"path"},"script":"set(2,2,2,'path');"}
                """, """
                {"action":"edit_scene","changes":[{"step_id":"gate","script":"set(9,2,9,'gate');setAnchor('entry',9,3,9,'walkable','west');"},{"step_id":"path","script":"broken();"}]}
                """, """
                {"action":"edit_scene","changes":[{"step_id":"gate","file":"gate-v97.js"},{"step_id":"path","file":"path-v98.js","edits":[{"start_line":1,"end_line":1,"replace":"var a=anchor('entry');set(a.x-1,2,a.z,'path');"}]}]}
                """, "{\"action\":\"finish\"}"));
        assertEquals(3, archive.load().manifest().sceneVersion());
        assertEquals(2, result.compiledBlocks().size());
        assertTrue(result.compiledBlocks().containsKey(new BlockPos(8, 2, 9)));
        assertEquals(4, archive.load().manifest().layerHistory().size());
    }

    @Test
    void duplicateReadReusesWorkingSetAndCanRefreshAfterFailure() {
        var memory = new DirectorMemory();
        var request = JsonParser.parseString("{\"action\":\"read_script\",\"step_id\":\"gate\"}").getAsJsonObject();
        var count = new java.util.concurrent.atomic.AtomicInteger();
        memory.failed("gate", "fix gate-v2.js");
        for (int i = 0; i < 7; i++) {
            memory.remember("query", "read");
            memory.query(request, () -> "FILE: gate-v2.js line " + count.incrementAndGet() + "\nlarge payload");
            memory.observed("read");
            request.addProperty("offset", 0);
        }
        assertEquals(1, count.get());
        assertTrue(memory.context("").contains("fix gate-v2.js"));
        assertTrue(memory.context("").contains("7 consecutive inspection"));
        assertFalse(memory.context("").contains("large payload"));
        request.addProperty("refresh", true);
        assertEquals("updated", memory.query(request, () -> "updated"));
        memory.changed("gate");
        assertTrue(memory.context("").isEmpty());
    }

    @Test
    void pairsCameraViewsInRequestOrder() throws Exception {
        var frames = new java.util.ArrayList<String>();
        for (int color : List.of(0xFF0000, 0x00FF00)) {
            var frame = new java.awt.image.BufferedImage(1, 1, java.awt.image.BufferedImage.TYPE_INT_RGB);
            frame.setRGB(0, 0, color);
            var bytes = new java.io.ByteArrayOutputStream();
            javax.imageio.ImageIO.write(frame, "png", bytes);
            frames.add(java.util.Base64.getEncoder().encodeToString(bytes.toByteArray()));
        }
        var joined = java.util.Base64.getDecoder().decode(MasterArchitectOrchestrator.joinViews(frames));
        var sheet = javax.imageio.ImageIO.read(new java.io.ByteArrayInputStream(joined));
        assertEquals(0xFF0000, sheet.getRGB(512, 384) & 0xffffff);
        assertEquals(0x00FF00, sheet.getRGB(1536, 384) & 0xffffff);
    }

    @Test
    void fourCamerasPreservePanelOrderAndAllowLevelAndVerticalAngles() throws Exception {
        var colors = List.of(0xFF0000, 0x00FF00, 0x0000FF, 0xFFFF00);
        var frames = new java.util.ArrayList<String>();
        for (int rgb : colors) {
            var frame = new java.awt.image.BufferedImage(1, 1, java.awt.image.BufferedImage.TYPE_INT_RGB);
            frame.setRGB(0, 0, rgb);
            var out = new java.io.ByteArrayOutputStream();
            javax.imageio.ImageIO.write(frame, "png", out);
            frames.add(java.util.Base64.getEncoder().encodeToString(out.toByteArray()));
        }
        for (int n : List.of(3, 4)) {
            var joined = java.util.Base64.getDecoder().decode(MasterArchitectOrchestrator.joinViews(frames.subList(0, n)));
            var sheet = javax.imageio.ImageIO.read(new java.io.ByteArrayInputStream(joined));
            for (int i = 0; i < n; i++) assertEquals(colors.get(i), sheet.getRGB(512 + 1024 * (i % 2), 384 + 768 * (i / 2)) & 0xffffff);
        }
        for (float pitch : List.of(0f, 90f, -90f)) {
            var pose = PonderCaptureCoordinator.computePose(PonderCaptureCoordinator.CameraPreset.OBLIQUE_OVERVIEW,
                    BOX, null, "south", 0f, pitch, 1f);
            assertEquals(pitch, pose.pitch());
        }
    }

    @Test
    void projectionAndPlayerReferenceAreAvailableDuringDirectEdits(@TempDir Path work) throws Exception {
        var step = new java.util.concurrent.atomic.AtomicInteger();
        var camera = new MockCamera();
        var result = new MasterArchitectOrchestrator(BOX, terrain(), (messages, input, image, progress) -> {
            switch (step.incrementAndGet()) {
                case 1:
                    assertEquals(PNG, image);
                    return reply("""
                        {"action":"build","step":{"id":"orb"},"script":"ellipsoid(8,8,8,4,5,3,'stone',true);","projection":true,"compare_reference":true}
                        """);
                case 2:
                    assertNotNull(image);
                    assertTrue(input.contains("Left: player reference"), input);
                    assertTrue(input.contains("SOUTH, EAST, NORTH, TOP"), input);
                    return reply("{\"action\":\"reference\"}");
                case 3:
                    assertEquals(PNG, image);
                    return reply("{\"action\":\"projection\",\"faces\":[\"west\",\"top\"]}");
                default:
                    assertTrue(input.contains("[WEST, TOP]"), input);
                    assertNotNull(image);
                    return reply("{\"action\":\"finish\",\"panorama\":false}");
            }
        }, camera, options(work, true), null).run("Orb", PNG);
        assertEquals(4, step.get());
        assertNull(camera.lastFocus);
        assertEquals(List.of("orb"), result.acceptedModuleIds());
    }

    @Test
    void oneFailedViewDoesNotDropGoodPanelsOrBlockRetry(@TempDir Path work) throws Exception {
        var turns = new java.util.concurrent.atomic.AtomicInteger();
        var captures = new java.util.concurrent.atomic.AtomicInteger();
        PonderCaptureCoordinator.CaptureGateway camera = (task, id, version, preset, focus, anchor, facing, env, blocks) -> {
            boolean failed = captures.incrementAndGet() == 2;
            return CompletableFuture.completedFuture(new PonderCaptureCoordinator.CaptureResult(id, version, preset,
                    0f, 0f, 1f, failed ? null : PNG, failed ? "busy" : null));
        };
        new MasterArchitectOrchestrator(BOX, terrain(), (messages, input, image, progress) -> {
            switch (turns.incrementAndGet()) {
                case 1:
                    return reply("""
                        {"action":"build","step":{"id":"rock"},"script":"set(4,2,4,'stone');","cameras":[{"yaw":0},{"yaw":90},{"yaw":180},{"yaw":270}]}
                        """);
                case 2:
                    assertTrue(input.contains("busy") && input.contains("Panel 3:") && input.contains("Panels shown"), input);
                    assertNotNull(image);
                    return reply("{\"action\":\"view\",\"step_id\":\"rock\",\"yaw\":90}");
                default:
                    assertEquals(PNG, image);
                    return reply("{\"action\":\"finish\",\"panorama\":false}");
            }
        }, camera, options(work, true), null).run("rock", null);
        assertEquals(5, captures.get());
    }

    @Test
    void directorReceivesImageAndActualBlocksWithoutNestedModelCalls(@TempDir Path work) throws Exception {
        var archive = new MasterProjectArchive(work.resolve("projects"), SITE);
        String id = MasterProjectArchive.newProjectId();
        var step = new java.util.concurrent.atomic.AtomicInteger();
        var result = new MasterArchitectOrchestrator(BOX, terrain(), (messages, input, image, progress) -> {
            assertTrue(messages.getFirst().content().contains("find_materials"));
            assertTrue(messages.getFirst().content().contains("RHINO VOXEL"));
            return switch (step.incrementAndGet()) {
                case 1 -> reply("""
                        {"action":"write_library","name":"columns","script":"function post(x){box(x,2,4,x,5,4,'shaft');}"}
                        """);
                case 2 -> reply("""
                        {"action":"build","step":{"id":"gate"},"use":["columns"],"exact":{"shaft":"minecraft:gray_concrete"}}
                        ```js
                        post(4); post(9);
                        ```
                        """);
                case 3 -> {
                    assertNotNull(image, input);
                    assertEquals("assistant", messages.getLast().role());
                    assertTrue(messages.getLast().content().contains("post(9)"));
                    assertTrue(input.contains("shaft/BLOCK=[minecraft:gray_concrete]"), input);
                    yield reply("""
                            {"action":"batch","queries":[{"action":"survey","min_x":4,"max_x":4,"min_z":4,"max_z":4,"foot_y":3},
                            {"action":"find_materials","shape":"BLOCK","query":"gray_concrete"},{"action":"read_script","step_id":"gate"}]}
                            """);
                }
                case 4 -> {
                    assertTrue(input.contains("2:minecraft:gray_concrete"), input);
                    assertTrue(input.contains("BLOCK matches:"), input);
                    assertTrue(input.contains("1 | post(4)"), input);
                    yield reply("{\"action\":\"finish\",\"panorama\":false}");
                }
                default -> throw new AssertionError(input);
            };
        }, new MockCamera(), options(work, true), null, archive, null, id).run("Build a gate", null);
        assertEquals(4, result.callLog().size());
        assertTrue(result.callLog().stream().allMatch(call -> call.stage().equals("DECIDE")));
        var saved = archive.load();
        assertEquals(List.of("columns"), saved.manifest().imports().get("gate"));
        var resumed = run(work, archive, saved, id, new MockCamera(), false, "Add a post", input -> {}, "", List.of(
                """
                {"action":"revise","step_id":"gate","script":"post(4); post(9); post(12);"}
                """, "{\"action\":\"finish\"}"));
        assertEquals(12, resumed.compiledBlocks().size(), resumed.summary());
        assertTrue(resumed.compiledBlocks().get(new BlockPos(12, 5, 4)).is(Blocks.GRAY_CONCRETE));
    }

    @Test
    void directorCanPatchFailedSourceWithoutLosingPreviousScene(@TempDir Path work) throws Exception {
        var archive = new MasterProjectArchive(work.resolve("projects"), SITE);
        var result = run(work, archive, null, MasterProjectArchive.newProjectId(), new MockCamera(), false,
                "Extend bridge", input -> {
                    if (input.contains("Failed file")) {
                        assertTrue(input.contains("bridge-v65.js"), input);
                        assertTrue(input.contains("ACCEPTED SCENE (version 1)"));
                    }
                }, "", List.of(
                """
                {"action":"build","step":{"id":"bridge"},"script":"set(3,2,2,'deck');"}
                """, """
                {"action":"revise","step_id":"bridge","script":"set(3,2,2,'deck');\\nbroken();"}
                """, """
                {"action":"revise","step_id":"bridge","file":"bridge-v65.js","edits":[{"start_line":2,"end_line":2,"replace":"set(4,2,2,'deck');"}]}
                """, "{\"action\":\"finish\"}"));
        assertEquals(2, result.compiledBlocks().size(), result.summary());
        assertEquals(2, archive.load().manifest().sceneVersion());
    }

    @Test
    void unavailableMaterialsAreReportedAndExactRepaintIsLocal(@TempDir Path work) {
        var archive = new MasterProjectArchive(work.resolve("projects"), SITE);
        var result = run(work, archive, null, MasterProjectArchive.newProjectId(), new MockCamera(), false,
                "Build garden", input -> {
                    if (input.contains("Accepted beds v33")) assertTrue(input.contains("till manually"), input);
                }, "", List.of("""
                {"action":"build","step":{"id":"beds"},"script":"set(1,2,2,'minecraft:farmland');set(2,2,2,'edge');set(3,2,2,'path');",
                 "exact":{"edge":"minecraft:gray_concrete","path":"minecraft:stone_bricks"}}
                """, """
                {"action":"repaint","step_id":"beds","exact":{"edge":"minecraft:white_concrete"}}
                """, "{\"action\":\"finish\"}"));
        assertTrue(result.compiledBlocks().get(new BlockPos(2, 2, 2)).is(Blocks.WHITE_CONCRETE));
        assertTrue(result.compiledBlocks().get(new BlockPos(3, 2, 2)).is(Blocks.STONE_BRICKS));
    }

    @Test
    void restoresProjectAndUsesFilesAndCameraToExtendAndReviseAcrossRuns(@TempDir Path work) throws Exception {
        MasterProjectArchive archive = new MasterProjectArchive(work.resolve("projects"), SITE);
        String projectId = MasterProjectArchive.newProjectId();
        var camera = new MockCamera();
        var first = run(work, archive, null, projectId, camera, true, "Build a village", input -> {
            assertTrue(input.contains("PROJECT CONVERSATION: " + projectId));
        }, List.of(
                """
                {"action":"build","plan":{"title":"Hillside village","layout":"Courtyard then main hall"},
                 "step":{"id":"courtyard","output_anchors":[{"name":"court_east","x":8,"y":3,"z":6,"role":"walkway"}]},
                 "script":"box(4,2,4,8,2,8,'foundation');",
                 "palette":{"foundation":{"color":"#707478","texture":"stone"}}}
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
                    {"action":"build","step":{"id":"hall","depends_on":["courtyard"],"input_anchors":["court_east"]},
                     "script":"var a = anchor('court_east'); if (a.y !== 3) throw Error('bad anchor'); box(9,2,4,14,2,8,'foundation'); set(14,3,4,'foundation');",
                     "palette":{"foundation":{"color":"#707478","texture":"stone"}}}
                    """;
        });
        observations.add((input, image) -> "{\"action\":\"finish\",\"summary\":\"The hall is ready\"}");
        var second = new MasterArchitectOrchestrator(BOX, original.terrain(), (messages, input, image, progress) -> {
            assertTrue(messages.getFirst().content().contains("SmartBuilder building agent"));
            assertTrue(input.contains("PROJECT CONVERSATION: " + projectId), input);
            return reply(observations.removeFirst().apply(input, image));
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

        var thirdTurn = new java.util.concurrent.atomic.AtomicInteger();
        var third = run(work, archive, extended, projectId, camera, false, "Shorten the hall", input -> {
            if (thirdTurn.incrementAndGet() == 1) assertTrue(input.contains("The hall is ready"), input);
        }, List.of(
                """
                {"action":"revise","step_id":"hall","script":"box(9,2,4,12,2,8,'foundation');"}
                """,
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
                List.of(
                "{\"action\":\"revise\",\"step_id\":\"hall\"}",
                "{\"action\":\"finish\",\"partial\":true,\"remaining\":\"Missing script\"}"));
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
    void deliversAndArchivesBuildWhenBudgetExhaustsAfterDirectEdit(@TempDir Path work) throws Exception {
        var archive = new MasterProjectArchive(work.resolve("projects"), SITE);
        var camera = new MockCamera();
        String id = MasterProjectArchive.newProjectId();
        var calls = new java.util.concurrent.atomic.AtomicInteger();
        var first = new MasterArchitectOrchestrator(BOX, terrain(), (messages, input, image, progress) -> {
            if (calls.incrementAndGet() == 1) {
                return reply("""
                        {"action":"build","step":{"id":"island"},"script":"box(4,2,4,8,2,8,'foundation');",
                         "palette":{"foundation":{"color":"#707478","texture":"stone"}},
                         "camera_preset":"TOP_DOWN","focus":{"x":7,"y":2,"z":6,"radius":4}}
                        """);
            }
            return reply("""
                    {"action":"view","camera_preset":"TOP_DOWN","focus":{"x":7,"y":2,"z":6,"radius":4}}
                    """);
        }, camera, new MasterArchitectOrchestrator.Options(new AgentBudgetTracker.Config(2, 200_000, 30_000),
                ModpackBlockMatcher.Scope.ALL_VANILLA, true, 1000, null, work), null, archive, null, id).run("Build an island", null);
        assertTrue(first.stoppedByBudgetOrTimeout());
        assertEquals(List.of("island"), first.acceptedModuleIds(), first.summary());
        assertTrue(first.compiledBlocks().containsKey(new BlockPos(8, 2, 7)));
        assertEquals(new SelectionBox(ORIGIN.offset(3, -2, 2), ORIGIN.offset(11, 6, 10)), camera.lastFocus);
        var saved = archive.load();
        assertNotNull(saved);
        assertEquals(1, saved.checkpoint().sceneVersion());
        assertEquals(first.compiledBlocks(), saved.restoreStore().compositeCompiledBlocks(false));
        assertTrue(saved.drafts().isEmpty());
        assertEquals(2, saved.manifest().shots().size());
    }

    @Test
    void appendOnlyPrefixStaysByteIdenticalWithinAndAcrossProjectTurns(@TempDir Path work) throws Exception {
        MasterProjectArchive archive = new MasterProjectArchive(work.resolve("projects"), SITE);
        String projectId = MasterProjectArchive.newProjectId();
        var camera = new MockCamera();
        List<List<OpenAiArchitectClient.ChatMessage>> run1FullTranscripts = new ArrayList<>();
        List<String> run1Replies = List.of(
                """
                {"action":"terrain","min_x":2,"max_x":12,"min_z":2,"max_z":12}
                """,
                """
                {"action":"build","step":{"id":"base","purpose":"foundation"},"script":"box(4,2,4,8,2,8,'foundation');","palette":{"foundation":{"color":"#707478","texture":"stone"}}}
                """,
                """
                {"action":"finish","panorama":false,"summary":"Base ready"}
                """
        );
        var idx1 = new java.util.concurrent.atomic.AtomicInteger();
        var run1 = new MasterArchitectOrchestrator(BOX, terrain(), (messages, input, image, progress) -> {
            int turn = idx1.getAndIncrement();
            List<OpenAiArchitectClient.ChatMessage> full = new ArrayList<>(messages);
            full.add(new OpenAiArchitectClient.ChatMessage("user", input));
            run1FullTranscripts.add(full);
            if (turn == 0) {
                assertTrue(input.contains("SITE (ground Y, not foot Y):"), input);
            } else {
                assertFalse(input.contains("SITE (ground Y, not foot Y):"), "Delta turns should not re-dump static site");
                // Strict byte-for-byte append-only prefix invariant!
                List<OpenAiArchitectClient.ChatMessage> prev = run1FullTranscripts.get(turn - 1);
                assertEquals(prev.size() + 1, messages.size(), "Each turn appends exactly 1 user + 1 assistant");
                for (int i = 0; i < prev.size(); i++) {
                    assertEquals(prev.get(i), messages.get(i), "Prefix diverged at index " + i + " on turn " + (turn + 1));
                }
                assertEquals(new OpenAiArchitectClient.ChatMessage("assistant", run1Replies.get(turn - 1)),
                        messages.get(messages.size() - 1));
            }
            return CompletableFuture.completedFuture(new OpenAiArchitectClient.LlmCallResult(
                    run1Replies.get(turn), 2500 + turn * 200, 120, true, 10, turn == 0 ? 0 : 2400 + (turn - 1) * 200));
        }, camera, options(work, false), null, archive, null, projectId).run("Build a base", null);

        assertTrue(run1.budgetSummary().contains("缓存命中"), run1.budgetSummary());
        assertEquals(3, run1FullTranscripts.size());

        // Cross-player-turn follow-up on the SAME project must inherit the exact byte-for-byte prefix from Run 1!
        var savedAfterRun1 = archive.load();
        assertNotNull(savedAfterRun1);
        assertFalse(savedAfterRun1.manifest().conversation().isEmpty());

        List<OpenAiArchitectClient.ChatMessage> expectedFollowUpPrefix = new ArrayList<>(run1FullTranscripts.get(2));
        expectedFollowUpPrefix.add(new OpenAiArchitectClient.ChatMessage("assistant", run1Replies.get(2)));

        var idx2 = new java.util.concurrent.atomic.AtomicInteger();
        var run2Replies = List.of(
                """
                {"action":"build","step":{"id":"wall","purpose":"wall"},"script":"box(4,3,4,8,5,4,'wall');","palette":{"wall":{"color":"#D0C8B8","texture":"stone"}}}
                """,
                """
                {"action":"finish","panorama":false,"summary":"Wall added"}
                """
        );
        new MasterArchitectOrchestrator(BOX, savedAfterRun1.terrain(), (messages, input, image, progress) -> {
            int turn = idx2.getAndIncrement();
            if (turn == 0) {
                assertEquals(expectedFollowUpPrefix, messages, "Follow-up Turn 1 must preserve exact Run 1 prefix for cache hit");
                assertFalse(input.contains("SITE (ground Y, not foot Y):"), "Restored transcript already has SITE in prefix");
            }
            return reply(run2Replies.get(turn));
        }, camera, options(work, false), null, archive, savedAfterRun1, projectId).run("Add a north wall", null);

        // Undo rewinds persisted conversation back to Run 1's exact transcript!
        var afterRun2 = archive.load();
        assertTrue(afterRun2.manifest().conversation().size() > savedAfterRun1.manifest().conversation().size());
        var undone = archive.loadPrevious(afterRun2.checkpoint());
        assertEquals(savedAfterRun1.manifest().conversation(), undone.manifest().conversation());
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
        return new MasterArchitectOrchestrator.Options(new AgentBudgetTracker.Config(25, 200_000, 30_000),
                ModpackBlockMatcher.Scope.ALL_VANILLA, visual, 1000, null, work);
    }

    private static MasterArchitectOrchestrator.MasterRunResult run(Path work, MasterProjectArchive archive,
            MasterProjectArchive.Snapshot prior, String id, MockCamera camera, boolean visual, String request,
            java.util.function.Consumer<String> plannerCheck, String unusedScript, List<String> actions) {
        return run(work, archive, prior, id, camera, visual, request, plannerCheck, actions);
    }

    private static MasterArchitectOrchestrator.MasterRunResult run(Path work, MasterProjectArchive archive,
            MasterProjectArchive.Snapshot prior, String id, MockCamera camera, boolean visual, String request,
            java.util.function.Consumer<String> plannerCheck, List<String> actions) {
        var queue = new ArrayDeque<>(actions);
        var result = new MasterArchitectOrchestrator(BOX, prior == null ? terrain() : prior.terrain(), (messages, input, image, progress) -> {
            assertTrue(messages.getFirst().content().contains("SmartBuilder building agent"));
            plannerCheck.accept(input);
            return reply(queue.removeFirst());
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
        private ReviewView lastView;

        @Override
        public CompletableFuture<PonderCaptureCoordinator.CaptureResult> captureView(String task, String step, int version,
                PonderCaptureCoordinator.CameraPreset preset, SelectionBox focus, BlockPos anchor, String facing,
                boolean terrain, Map<BlockPos, BlockState> blocks, Float yaw, Float pitch, Float zoom, ReviewView view) {
            lastView = view;
            assertEquals(view.terrain(), terrain);
            return captureWithOverrides(task, step, version, preset, focus, anchor, facing, terrain, blocks, yaw, pitch, zoom);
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
                    step, version, preset, pose.yaw(), pose.pitch(), pose.zoom(), PNG, null));
        }
    }
}
