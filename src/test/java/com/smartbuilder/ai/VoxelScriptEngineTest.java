package com.smartbuilder.ai;

import com.smartbuilder.data.SelectionBox;
import net.minecraft.core.BlockPos;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class VoxelScriptEngineTest {
    private static final SelectionBox BOX = new SelectionBox(BlockPos.ZERO, new BlockPos(22, 10, 51));

    @Test
    void arrayBackedBridgeDeckLeavesTheArchOpeningClear() {
        var result = VoxelScriptEngine.execute("""
                let deck = [];
                let soffitByDistance = [6, 6, 6, 6, 6, 5, 5, 5, 5, 4, 4, 4, 3, 3, 2, 1];
                for (let z = 11; z <= 41; z++) {
                    let d = abs(z - 26);
                    let y = 3;
                    if (d <= 4) { y = 7; }
                    else if (d <= 8) { y = 6; }
                    else if (d <= 11) { y = 5; }
                    else if (d <= 14) { y = 4; }
                    deck[z - 11] = y;
                }
                for (let index = 0; index < deck.length; index++) {
                    let z = index + 11;
                    let y = deck[index];
                    let soffit = soffitByDistance[abs(z - 26)];
                    clear(6, 0, z, 16, y - 1, z);
                    box(8, soffit, z, 14, y - 1, z, 'arch_barrel');
                    set(11, y, z, 'bridge_deck');
                }
                """, BOX, null);

        assertTrue(result.parseWarnings().isEmpty());
        assertEquals(0, result.outOfBoundsCount());
        assertEquals(VoxelScriptEngine.BlockShape.AIR, result.voxels().get(new BlockPos(11, 0, 26)).shape());
        assertEquals(VoxelScriptEngine.BlockShape.AIR, result.voxels().get(new BlockPos(11, 5, 26)).shape());
        assertEquals("arch_barrel", result.voxels().get(new BlockPos(11, 6, 26)).partTag());
        assertEquals("bridge_deck", result.voxels().get(new BlockPos(11, 7, 26)).partTag());
        assertEquals("arch_barrel", result.voxels().get(new BlockPos(11, 1, 11)).partTag());
    }

    @Test
    void sparseArrayIndicesStaySafeAndRunawayLoopsTripWatchdog() {
        var sparse = VoxelScriptEngine.execute("let heights = []; heights[4294967296] = 7; set(1, 1, 1, 'stone');", BOX, null);
        assertEquals("stone", sparse.voxels().get(new BlockPos(1, 1, 1)).partTag());

        var macro = VoxelScriptEngine.execute("ellipsoid(10, 5, 10, 2, 2, 2, 'dome_wall', false);", BOX, null);
        assertTrue(macro.voxels().containsKey(new BlockPos(10, 5, 10)));

        assertThrows(RuntimeException.class,
                () -> VoxelScriptEngine.execute("while (true) { var x = 1; }", BOX, null));
    }
}
