package com.smartbuilder.ai.master;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.smartbuilder.ai.ModpackBlockMatcher;
import com.smartbuilder.ai.OpenAiArchitectClient;
import com.smartbuilder.data.MasterWandData;
import com.smartbuilder.data.SelectionBox;
import io.netty.buffer.Unpooled;
import net.minecraft.core.BlockPos;
import net.minecraft.nbt.NbtOps;
import net.minecraft.world.level.block.Blocks;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class WorldReferenceTest {
    private final TerrainSnapshot terrain = TerrainSnapshot.synthetic(8, 8, 8, (x, z) -> 5);
    private final SelectionBox box = terrain.innerBox();
    private final SelectionBox outer = new SelectionBox(new BlockPos(-1,-1,-1), new BlockPos(8,8,8));
    private final WorldReference world = new WorldReference(outer, box, p -> {
        if (p.getX() == 8) return null;
        if (p.getX() == -1) return Blocks.WATER.defaultBlockState();
        if (p.getY() == 5) return Blocks.OAK_LOG.defaultBlockState();
        return (p.getY() == 0 ? Blocks.STONE : Blocks.AIR).defaultBlockState();
    });

    @Test void snapshotsRespectOriginAndAreIndependentAcrossTurns() {
        BlockPos base = new BlockPos(-200, 85, 137);
        var site = new SelectionBox(base, base.offset(7,7,7));
        var bounds = new SelectionBox(base.offset(-1,-1,-1),base.offset(8,8,8));
        var original = new WorldReference(bounds,site,p -> (p.equals(base.west()) ? Blocks.STONE : Blocks.AIR).defaultBlockState());
        var updated = new WorldReference(bounds,site,p -> Blocks.AIR.defaultBlockState());
        assertTrue(original.at(-1,0,0).is(Blocks.STONE));
        assertTrue(updated.at(-1,0,0).isAir());
        assertNull(original.at(9,0,0));
        assertNull(original.at(Integer.MIN_VALUE,0,0));
        assertTrue(world.query(JsonParser.parseString("{x:1,y:5,z:1}").getAsJsonObject()).contains("oak_log[axis=y]"));
        assertTrue(world.query(JsonParser.parseString("{min_x:6,max_x:8,min_z:0,max_z:0,min_y:4,max_y:5}")
                .getAsJsonObject()).contains("y=5\nAA?\ny=4\n..?"));
    }

    @Test void existingRoofDoesNotBlockPassageAndEditsTakePrecedence() {
        JsonObject q = JsonParser.parseString("{min_x:2,max_x:2,min_z:3,max_z:3,foot_y:1}").getAsJsonObject();
        assertTrue(SiteSurvey.describe(q,box,terrain,Map.of()).contains("5/-/#"));
        assertTrue(SiteSurvey.describe(q,box,terrain,Map.of(),world).contains("5/-/+"));
        assertTrue(SiteSurvey.describe(q,box,terrain,Map.of(new BlockPos(2,2,3), Blocks.STONE.defaultBlockState()), world).contains("5/2/#"));
    }

    @Test void impactSeparatesReplacementsFromAdditionsAndUnknownCells() {
        var impact = world.changes(Map.of(new BlockPos(0,0,0), Blocks.STONE.defaultBlockState(),
                new BlockPos(0,1,0), Blocks.STONE.defaultBlockState(), new BlockPos(0,5,0), Blocks.AIR.defaultBlockState(),
                new BlockPos(8,0,0), Blocks.STONE.defaultBlockState()));
        assertEquals(1, impact.replacements());
        assertEquals(1, impact.unknown());
        assertTrue(impact.note().contains("oak_log"));
    }

    @Test void scriptsSeeOriginalBlocksOnlyInReferenceMode() {
        var module = new MasterPlan.ModuleSpec("step", "Test", "", MasterPlan.siteBounds(box),
                List.of(), List.of(), List.of(), new MasterPlan.TerrainConstraint("auto", 0, 0, 0, 0, false, false),
                List.of(), "OBLIQUE_OVERVIEW");
        var view = new LayeredVoxelStore(terrain).createReadOnlyUpstreamView("step");
        var result = RhinoModuleExecutor.execute("""
                if (world.isAir(2,1,3) && world.isSolid(2,0,3) && world.isFluid(-1,1,3)
                    && world.getBlock(2,5,3)==='minecraft:oak_log' && world.getState(2,5,3).axis==='y'
                    && world.getTopY(2,3)===5 && world.getBlock(8,0,0)===null && !world.isAir(8,0,0))
                    set(2,1,3,'post');
                """, module,box,view,world);
        assertEquals(1,result.voxels().size());
        assertEquals(1,RhinoModuleExecutor.execute("if(typeof world==='undefined') set(1,2,3,'post');",module,box,view).voxels().size());
    }

    @Test void originalViewQueriesAndBuildUseSeparateLayers(@TempDir Path workspace) {
        var calls = new AtomicInteger();
        var screenshots = new AtomicInteger();
        MasterArchitectOrchestrator.LlmGateway llm = (messages, input, image, callback) -> {
            assertTrue(input.contains("WORLD REFERENCE"));
            String result = switch (calls.incrementAndGet()) {
                case 1 -> {
                    assertEquals("site-image", image);
                    yield "{\"action\":\"world\",\"x\":1,\"y\":5,\"z\":1}";
                }
                case 2 -> {
                    assertTrue(input.contains("axis=y"), input);
                    yield AgentWorkspace.json(Map.of("action", "build", "capture", false,
                            "step", Map.of("id","post"),"script","if(world.isAir(1,1,1)) set(1,1,1,'post');",
                            "palette", Map.of("post", Map.of("color", "#707478", "texture", "stone"))));
                }
                case 3 -> "{\"action\":\"view\",\"original\":true,\"camera_preset\":\"TOP_DOWN\"}";
                case 4 -> {
                    assertEquals("site-image", image);
                    yield "{\"action\":\"finish\",\"panorama\":false}";
                }
                default -> throw new AssertionError(input);
            };
            return CompletableFuture.completedFuture(new OpenAiArchitectClient.LlmCallResult(result, 100, 50, true, 5));
        };
        var agent = new MasterArchitectOrchestrator(box, terrain, llm, (task, id, ver, preset, focus, anchor, facing, surroundings, blocks) -> {
            screenshots.incrementAndGet();
            assertTrue(surroundings && blocks.isEmpty());
            assertEquals(outer, focus);
            return CompletableFuture.completedFuture(new PonderCaptureCoordinator.CaptureResult(id,ver,preset,45,28,1,"site-image",null));
        }, new MasterArchitectOrchestrator.Options(new AgentBudgetTracker.Config(10,150000,30000L,0,0,1),
                ModpackBlockMatcher.Scope.ALL_VANILLA,true,1000,null,workspace), null,null,null,"test",world);
        var result = agent.run("Add a post",null);
        assertEquals(List.of("post"),result.acceptedModuleIds(),result.summary());
        assertEquals(1,result.compiledBlocks().size());
        assertEquals(2,screenshots.get());
    }

    @Test void wandReadsOldDataAndKeepsModeAcrossNetworkAndCenterChanges() {
        assertFalse(MasterWandData.CODEC.parse(NbtOps.INSTANCE,new net.minecraft.nbt.CompoundTag()).result().orElseThrow().worldReference());
        var data = MasterWandData.DEFAULT.withConfig(2,3,4,5,6,7,8,false,true,true).withCenter(new BlockPos(3,5,7)).clamped();
        assertTrue(data.worldReference());
        assertFalse(data.withConfig(2,3,4,5,6,7,8,true,true).worldReference());
        var buf = Unpooled.buffer();
        try {
            MasterWandData.STREAM_CODEC.encode(buf,data);
            assertEquals(data,MasterWandData.STREAM_CODEC.decode(buf));
        } finally { buf.release(); }
    }
}
