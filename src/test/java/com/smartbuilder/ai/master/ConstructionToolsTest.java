package com.smartbuilder.ai.master;

import com.smartbuilder.ai.VoxelScriptEngine;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.Blocks;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class ConstructionToolsTest {
    private final TerrainSnapshot terrain = TerrainSnapshot.synthetic(8, 8, 8, (x, z) -> 0);
    private final LayeredVoxelStore store = new LayeredVoxelStore(terrain);

    private RhinoModuleExecutor.ModuleExecResult execute(String code) {
        var module = new MasterPlan.ModuleSpec("step", "Test", "", MasterPlan.siteBounds(terrain.innerBox()),
                List.of(), List.of(), List.of(), new MasterPlan.TerrainConstraint("auto", 0, 0, 0, 0, false, false),
                List.of(), "OBLIQUE_OVERVIEW");
        return RhinoModuleExecutor.execute(code, module, terrain.innerBox(), store.createReadOnlyUpstreamView("step"));
    }

    @Test void emptyResultsExplainFiltersProtectionAndCoordinates() {
        var previous = execute("clear(2,2,2,2,3,2);");
        store.commitCandidate(new LayeredVoxelStore.ModuleLayer("prior", 1, "", previous.voxels(), Map.of(), Map.of(), Map.of(), 0, 0));
        String note = execute("fillColumn(2,2,2,3,'soil'); fillColumn(1,1,6,4,'soil'); fillColumn(44,1,4,6,'soil'); set(2,-4,1,'stone');").emptyReason();
        assertTrue(note.contains("2 protected edits") && note.contains("bottom > top: 1"), note);
        assertTrue(note.contains("outside columns=1") && note.contains("Y=0..7") && note.contains("-4"), note);
        String filtered = execute("if(acceptedAt(2,3,2)===null) set(2,3,2,'soil');").emptyReason();
        assertTrue(filtered.contains("hits=1/1") && filtered.contains("filters"), filtered);
    }

    @Test void hugeCuboidsClipWithoutAddingArtificialEndCaps() {
        var huge = execute("box(-2147483648,1,1,2147483647,1,1,'rock');");
        assertEquals(8, huge.voxels().size());
        assertEquals(Integer.MAX_VALUE, huge.outOfInnerBoxCount());
        var shell = execute("hollowBox(4,4,4,-2,0,0,'stone');");
        assertEquals(5*5*5 - 4*3*3, shell.voxels().size());
        assertFalse(shell.voxels().containsKey(new BlockPos(0, 2, 2)));
        assertEquals(7*5*5 - 5*3*3 - shell.voxels().size(), shell.outOfInnerBoxCount());
        var air = execute("clear(2,-1,1,2,1,1);");
        assertEquals(1, air.outOfInnerBoxCount());
        assertEquals(VoxelScriptEngine.BlockShape.AIR, air.voxels().get(new BlockPos(2,0,1)).shape());
    }

    @Test void ellipsoidRespectsRadiiAndPreservesExistingInterior() {
        var shell = execute("set(3,3,3,'inside'); ellipsoid(3,3,3,3,2,2,'shell',true);");
        assertEquals("inside", shell.voxels().get(new BlockPos(3,3,3)).partTag());
        assertEquals("shell", shell.voxels().get(new BlockPos(6,3,3)).partTag());
        assertFalse(shell.voxels().containsKey(new BlockPos(3,6,3)));
        assertTrue(execute("ellipsoid(3,3,3,3,2,2,'solid',false);").voxels().size() > shell.voxels().size());
    }

    @Test void fractionalEllipsoidSpansMatchClippedVoxelCenterDistances() {
        for (boolean hollow : List.of(true, false)) {
            var result = execute("ellipsoid(0.5,3.25,2.75,4.5,3.5,5,'stone'," + hollow + ");");
            for (BlockPos p : BlockPos.betweenClosed(0, 0, 0, 7, 7, 7)) {
                double x = p.getX() - 0.5, y = p.getY() - 3.25, z = p.getZ() - 2.75;
                boolean outside = x*x/20.25 + y*y/12.25 + z*z/25 > 1;
                boolean interior = x*x/12.25 + y*y/6.25 + z*z/16 <= 1;
                assertEquals(!outside && !(hollow && interior), result.voxels().containsKey(p), p.toString());
            }
        }
    }

    @Test void projectionResolvesOcclusionAndIgnoresAir() {
        var scene = Map.of(new BlockPos(4, 3, 4), Blocks.BLACK_CONCRETE.defaultBlockState(),
                new BlockPos(4, 3, 6), Blocks.WHITE_CONCRETE.defaultBlockState(),
                new BlockPos(4, 3, 7), Blocks.AIR.defaultBlockState());
        var sheet = VoxelProjection.render(scene, List.of(VoxelProjection.Face.SOUTH, VoxelProjection.Face.NORTH,
                VoxelProjection.Face.EAST, VoxelProjection.Face.TOP));
        int white = sheet.getRGB(384,384), black = sheet.getRGB(1152,384);
        assertNotEquals(white, black);
        assertEquals(white, sheet.getRGB(140,1152));
        assertEquals(black, sheet.getRGB(628,1152));
        assertEquals(white, sheet.getRGB(1152,1396));
        assertEquals(black, sheet.getRGB(1152,908));
        assertThrows(IllegalArgumentException.class, () -> VoxelProjection.render(Map.of(), List.of(VoxelProjection.Face.TOP)));
    }
}
