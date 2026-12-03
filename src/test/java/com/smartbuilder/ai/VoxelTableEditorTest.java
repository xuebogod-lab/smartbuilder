package com.smartbuilder.ai;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.smartbuilder.ai.VoxelScriptEngine.BlockShape;
import com.smartbuilder.data.SelectionBox;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class VoxelTableEditorTest {
    private static final SelectionBox BOX = new SelectionBox(new BlockPos(10, 64, 20), new BlockPos(30, 74, 40));

    @Test
    void successiveBridgeEditsRemoveOnlyRequestedRowsAndPreserveTheArchiveForUndo() {
        var original = VoxelScriptEngine.execute("""
                box(1, 1, 2, 5, 1, 4, 'underdeck');
                box(1, 1, 8, 5, 1, 8, 'underdeck');
                box(1, 5, 2, 5, 5, 4, 'deck');
                """, BOX, null);
        var first = VoxelTableEditor.apply(original, BOX, 1, json("""
                {"revision":1,"ops":[{"op":"remove","tag":"underdeck","from":[5,1,4],"to":[1,1,2]}]}
                """));
        var second = VoxelTableEditor.apply(first.shape(), BOX, 2, json("""
                {"revision":2,"ops":[
                  {"op":"clear","from":[2,0,3],"to":[3,1,3]},
                  {"op":"put","from":[3,4,3],"voxel":{"shape":"STAIRS","tag":"arch_ring","facing":"north","topHalf":true}}
                ]}
                """));
        var removed = new BlockPos(1, 1, 2);
        assertEquals(15, first.changedEntries());
        assertTrue(original.voxels().containsKey(removed));
        assertFalse(first.shape().voxels().containsKey(removed));
        assertFalse(second.shape().voxels().containsKey(removed));
        assertEquals(BlockShape.AIR, second.shape().voxels().get(new BlockPos(2, 0, 3)).shape());
        assertEquals(BlockShape.AIR, second.shape().voxels().get(new BlockPos(3, 1, 3)).shape());
        assertEquals("underdeck", second.shape().voxels().get(new BlockPos(1, 1, 8)).partTag());
        assertEquals("deck", second.shape().voxels().get(new BlockPos(3, 5, 3)).partTag());
        var arch = second.shape().voxels().get(new BlockPos(3, 4, 3));
        assertEquals(BlockShape.STAIRS, arch.shape());
        assertEquals(Direction.NORTH, arch.facing());
        assertTrue(arch.topHalf());
        assertTrue(second.shape().tagShapes().get("arch_ring").contains(BlockShape.STAIRS));
        assertFalse(second.shape().tagShapes().containsKey("air"));
        assertEquals(5, second.changedEntries());
    }

    @Test
    void invalidOperationsRejectTheWholeBatchAndNoOpsKeepTheCurrentTable() {
        var original = VoxelScriptEngine.execute("set(1, 1, 1, 'deck');", BOX, null);
        assertThrows(IllegalArgumentException.class, () -> VoxelTableEditor.apply(original, BOX, 3, json("""
                {"revision":3,"ops":[{"op":"remove","tag":"deck"},{"op":"clear","from":[21,1,1]}]}
                """)));
        assertThrows(IllegalArgumentException.class, () -> VoxelTableEditor.apply(original, BOX, 3, json("""
                {"revision":2,"ops":[{"op":"remove","tag":"deck"}]}
                """)));
        assertThrows(IllegalArgumentException.class, () -> VoxelTableEditor.apply(original, BOX, 3, json("""
                {"revision":3,"ops":[{"op":"clear","from":[0,0.5,0]}]}
                """)));
        assertEquals("deck", original.voxels().get(new BlockPos(1, 1, 1)).partTag());
        assertSame(original, VoxelTableEditor.apply(original, BOX, 3, json("""
                {"revision":3,"ops":[]}
                """)).shape());
    }

    @Test
    void contextUsesFullRowsForSmallTablesAndBoundedLookupsForLargeOnes() {
        var small = VoxelScriptEngine.execute("stairs(2, 1, 3, 'arch', 'south', 'top');", BOX, null);
        var smallContext = VoxelTableEditor.describe(small, BOX, 7);
        var row = smallContext.getAsJsonArray("rows").get(0).getAsJsonArray();
        assertEquals(7, smallContext.get("revision").getAsInt());
        assertEquals(2, row.get(0).getAsInt());
        assertEquals("south", row.get(5).getAsString());
        assertTrue(row.get(7).getAsBoolean());

        var large = VoxelScriptEngine.execute("box(0, 1, 0, 20, 1, 20, 'deck'); set(0, 2, 0, 'rail');", BOX, null);
        var largeContext = VoxelTableEditor.describe(large, BOX, 8);
        assertFalse(largeContext.has("rows"));
        assertEquals(441, largeContext.getAsJsonArray("parts").get(0).getAsJsonObject().get("count").getAsInt());
        var lookup = VoxelTableEditor.inspect(large, BOX, json("""
                {"tag":"deck"}
                """));
        assertTrue(lookup.get("truncated").getAsBoolean());
        assertEquals(160, lookup.getAsJsonArray("rows").size());
        var exact = VoxelTableEditor.inspect(large, BOX, json("""
                {"tag":"deck","from":[0,1,0],"to":[0,2,0]}
                """));
        assertEquals(1, exact.get("matches").getAsInt());
        assertFalse(exact.get("truncated").getAsBoolean());
    }

    private static JsonObject json(String text) {
        return JsonParser.parseString(text).getAsJsonObject();
    }
}
