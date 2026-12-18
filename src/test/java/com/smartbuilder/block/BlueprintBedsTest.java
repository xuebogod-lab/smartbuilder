package com.smartbuilder.block;

import com.smartbuilder.data.BlueprintData;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.level.block.BedBlock;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.properties.BedPart;
import org.junit.jupiter.api.Test;
import java.util.List;
import static org.junit.jupiter.api.Assertions.*;

class BlueprintBedsTest {
    @Test void pairsOnlyMatchingBlueprintCellsInEitherPrintOrder() {
        var beds = new BlueprintBeds();
        var pos = new BlockPos(17, 62, -4);
        var foot = Blocks.RED_BED.defaultBlockState().setValue(BedBlock.FACING, Direction.WEST).setValue(BedBlock.PART, BedPart.FOOT);
        var head = foot.setValue(BedBlock.PART, BedPart.HEAD);
        var h = new BlueprintData.BlockChange(0,0,0,"minecraft:red_bed[part=head,facing=west]");
        var f = new BlueprintData.BlockChange(1,0,0,"minecraft:red_bed[part=foot,facing=west]");
        for (var order : List.of(List.of(h,f),List.of(f,h))) {
            var bp = new BlueprintData("Bed", pos, 2,1,1, order);
            var mate = beds.mate(bp,pos,head,i -> order.get(i)==h ? head : foot);
            assertEquals(pos.east(),mate.pos());
            assertEquals(order.indexOf(f),mate.index());
            assertEquals(pos,beds.mate(bp,pos.east(),foot,i -> fail()).pos());
            assertNull(beds.mate(bp,pos,head.setValue(BedBlock.FACING,Direction.EAST),i -> fail()));
        }
        assertNull(beds.mate(new BlueprintData("Missing",pos,2,1,1,List.of(f)),pos.east(),foot,i -> foot));
    }
}
