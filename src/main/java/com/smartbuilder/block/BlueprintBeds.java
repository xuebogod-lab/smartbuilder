package com.smartbuilder.block;

import com.smartbuilder.data.BlueprintData;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.BedBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BedPart;

import java.util.HashMap;
import java.util.Map;
import java.util.function.IntFunction;

/** Index paired blueprinted positions only. Never extend a print outside its listed changes. */
final class BlueprintBeds {
    record Mate(int index, BlockPos pos, BlockState state) {}
    private BlueprintData source;
    private final Map<BlockPos, Mate> beds = new HashMap<>();

    Mate mate(BlueprintData bp, BlockPos pos, BlockState state, IntFunction<BlockState> resolve) {
        if (!(state.getBlock() instanceof BedBlock)) return null;
        if (source != bp) {
            beds.clear();
            for (int i = 0; i < bp.changes().size(); i++) {
                var change = bp.changes().get(i);
                if (!change.blockState().contains("_bed")) continue;
                var block = resolve.apply(i);
                if (block == null || !(block.getBlock() instanceof BedBlock)) continue;
                var location = change.worldPos(bp.origin());
                beds.put(location, new Mate(i, location, block));
            }
            source = bp;
        }
        var facing = state.getValue(BedBlock.FACING);
        var part = state.getValue(BedBlock.PART);
        var other = beds.get(pos.relative(part == BedPart.FOOT ? facing : facing.getOpposite()));
        if (other == null || !other.state().is(state.getBlock()) || other.state().getValue(BedBlock.FACING) != facing
                || other.state().getValue(BedBlock.PART) == part) return null;
        return other;
    }
}
