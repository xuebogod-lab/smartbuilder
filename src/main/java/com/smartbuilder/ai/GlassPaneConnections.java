package com.smartbuilder.ai;

import com.smartbuilder.data.SelectionBox;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.EmptyBlockGetter;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.IronBarsBlock;
import net.minecraft.world.level.block.StainedGlassPaneBlock;
import net.minecraft.world.level.block.TransparentBlock;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.level.material.FluidState;
import org.jetbrains.annotations.Nullable;

import java.util.HashMap;
import java.util.Map;

/** Resolves generated pane states against the composed scene used for preview and export. */
public final class GlassPaneConnections {
    private GlassPaneConnections() {}

    public static Map<BlockPos, BlockState> resolve(Map<BlockPos, BlockState> planned, SelectionBox box,
                                                    @Nullable BlockGetter world) {
        Map<BlockPos, BlockState> replacements = new HashMap<>();
        Map<Block, BlockState> fullGlass = new HashMap<>();
        var scene = new Scene(box, planned, replacements, world);
        // First seal broken windows. Every replacement presents a full connecting glass face.
        planned.forEach((local, state) -> {
            if (!isGlassPane(state)) return;
            BlockPos pos = box.min().offset(local);
            if (!spansWindow(scene, pos, (IronBarsBlock) state.getBlock())) {
                replacements.put(local, fullGlass.computeIfAbsent(state.getBlock(), GlassPaneConnections::fullGlassFor));
            }
        });
        // Compute the arms after all replacements are known, including across construction steps.
        planned.forEach((local, state) -> {
            if (!isGlassPane(state) || replacements.containsKey(local)) return;
            BlockPos pos = box.min().offset(local);
            IronBarsBlock pane = (IronBarsBlock) state.getBlock();
            BlockState connected = state
                    .setValue(BlockStateProperties.NORTH, connects(scene, pos, Direction.NORTH, pane))
                    .setValue(BlockStateProperties.SOUTH, connects(scene, pos, Direction.SOUTH, pane))
                    .setValue(BlockStateProperties.WEST, connects(scene, pos, Direction.WEST, pane))
                    .setValue(BlockStateProperties.EAST, connects(scene, pos, Direction.EAST, pane));
            if (connected != state) replacements.put(local, connected);
        });
        if (replacements.isEmpty()) return planned;
        var resolved = new HashMap<>(planned);
        resolved.putAll(replacements);
        return resolved;
    }

    private static boolean spansWindow(Scene scene, BlockPos pos, IronBarsBlock pane) {
        return supportsWindow(scene, pos, Direction.NORTH, pane) && supportsWindow(scene, pos, Direction.SOUTH, pane)
                || supportsWindow(scene, pos, Direction.WEST, pane) && supportsWindow(scene, pos, Direction.EAST, pane);
    }

    private static boolean supportsWindow(Scene scene, BlockPos pos, Direction direction, IronBarsBlock pane) {
        BlockPos adjacentPos = pos.relative(direction);
        BlockState adjacent = scene.getBlockState(adjacentPos);
        return isGlassPane(adjacent) || adjacent.isFaceSturdy(scene, adjacentPos, direction.getOpposite())
                && pane.attachsTo(adjacent, true);
    }

    private static boolean connects(Scene scene, BlockPos pos, Direction direction, IronBarsBlock pane) {
        BlockPos adjacentPos = pos.relative(direction);
        BlockState adjacent = scene.getBlockState(adjacentPos);
        return pane.attachsTo(adjacent, adjacent.isFaceSturdy(scene, adjacentPos, direction.getOpposite()));
    }

    private static boolean isGlassPane(BlockState state) {
        return state.getBlock() instanceof IronBarsBlock
                && ModpackBlockMatcher.isGlassPane(state.getBlock(), BuiltInRegistries.BLOCK.getKey(state.getBlock()));
    }

    private static BlockState fullGlassFor(Block block) {
        ResourceLocation id = BuiltInRegistries.BLOCK.getKey(block);
        if (id.getPath().endsWith("_pane")) {
            Block matching = BuiltInRegistries.BLOCK.get(id.withPath(path -> path.substring(0, path.length() - "_pane".length())));
            BlockState state = matching.defaultBlockState();
            if (matching instanceof TransparentBlock && !Block.isExceptionForConnection(state)
                    && Block.isShapeFullBlock(state.getCollisionShape(EmptyBlockGetter.INSTANCE, BlockPos.ZERO))
                    && Direction.Plane.HORIZONTAL.stream().allMatch(direction -> state.isFaceSturdy(
                            EmptyBlockGetter.INSTANCE, BlockPos.ZERO, direction))) {
                return state;
            }
        }
        if (block instanceof StainedGlassPaneBlock stained) {
            var idByColor = ResourceLocation.withDefaultNamespace(stained.getColor().getName() + "_stained_glass");
            return BuiltInRegistries.BLOCK.get(idByColor).defaultBlockState();
        }
        return Blocks.GLASS.defaultBlockState();
    }

    private record Scene(SelectionBox box, Map<BlockPos, BlockState> planned,
                         Map<BlockPos, BlockState> replacements, @Nullable BlockGetter world) implements BlockGetter {
        @Override
        public BlockState getBlockState(BlockPos pos) {
            if (box.contains(pos)) {
                BlockPos local = pos.subtract(box.min());
                BlockState state = replacements.get(local);
                if (state == null) state = planned.get(local);
                if (state != null) return state;
            }
            return world == null ? Blocks.AIR.defaultBlockState() : world.getBlockState(pos);
        }

        @Override
        public FluidState getFluidState(BlockPos pos) {
            return getBlockState(pos).getFluidState();
        }

        @Override
        public @Nullable BlockEntity getBlockEntity(BlockPos pos) {
            return world == null ? null : world.getBlockEntity(pos);
        }

        @Override
        public int getHeight() {
            return world == null ? box.sizeY() : world.getHeight();
        }

        @Override
        public int getMinBuildHeight() {
            return world == null ? box.min().getY() : world.getMinBuildHeight();
        }
    }
}
