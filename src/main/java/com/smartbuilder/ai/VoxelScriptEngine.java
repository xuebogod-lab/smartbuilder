package com.smartbuilder.ai;

import com.smartbuilder.ai.master.RhinoModuleExecutor;
import com.smartbuilder.data.SelectionBox;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.level.Level;
import org.jetbrains.annotations.Nullable;

import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Shared voxel block-geometry schema and Standard Mode script execution entry point.
 * Delegates JavaScript execution to the unified sandboxed Mozilla Rhino runtime in {@link RhinoModuleExecutor}.
 */
public final class VoxelScriptEngine {

    public enum BlockShape {
        AIR,
        BLOCK,
        PILLAR,
        STAIRS,
        SLAB,
        WALL,
        FENCE,
        TRAPDOOR,
        DOOR,
        GLASS,
        GLASS_PANE,
        LANTERN,
        TORCH,
        FLOWER_POT,
        LEAVES,
        CHAIN,
        CARPET,
        DECOR,
        WATER,
        GLOW
    }

    public record TaggedVoxel(
            BlockShape shape,
            String partTag,
            @Nullable Direction facing,
            @Nullable Direction.Axis axis,
            boolean topHalf,
            boolean openOrHanging
    ) {}

    public record ScriptResult(
            Map<BlockPos, TaggedVoxel> voxels,
            Set<String> usedTags,
            Map<String, Set<BlockShape>> tagShapes,
            int outOfBoundsCount,
            Set<String> unknownFunctions,
            List<String> parseWarnings
    ) {}

    private VoxelScriptEngine() {}

    public static ScriptResult execute(String script, SelectionBox innerBox, @Nullable Level level) {
        return RhinoModuleExecutor.executeStandard(script, innerBox, level);
    }

    public static void validateBeds(Map<BlockPos, TaggedVoxel> voxels) {
        // A clipped or overwritten bed half cannot survive a world update.
        for (var entry : voxels.entrySet()) {
            var v = entry.getValue();
            if (v.shape() != BlockShape.DECOR || !v.partTag().endsWith("_bed")) continue;
            var other = voxels.get(entry.getKey().relative(v.topHalf() ? v.facing().getOpposite() : v.facing()));
            if (other == null || other.shape() != BlockShape.DECOR || !v.partTag().equals(other.partTag())
                    || v.facing() != other.facing() || v.topHalf() == other.topHalf()) {
                throw new IllegalArgumentException("Bed clipped or overwritten at " + entry.getKey().toShortString()
                        + ". Leave both foot and head clear; head is one block in facing direction.");
            }
        }
    }
}
