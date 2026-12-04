package com.smartbuilder.ai;

import com.smartbuilder.data.SelectionBox;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.EmptyBlockGetter;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.FenceBlock;
import net.minecraft.world.level.block.FenceGateBlock;
import net.minecraft.world.level.block.IronBarsBlock;
import net.minecraft.world.level.block.StainedGlassPaneBlock;
import net.minecraft.world.level.block.TransparentBlock;
import net.minecraft.world.level.block.WallBlock;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.level.block.state.properties.WallSide;
import net.minecraft.world.level.material.FluidState;
import net.minecraft.world.phys.shapes.BooleanOp;
import net.minecraft.world.phys.shapes.Shapes;
import net.minecraft.world.phys.shapes.VoxelShape;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** Computes connections against the world with the proposed block edits applied. */
public final class SceneBlockConnections {
    private static final VoxelShape WALL_POST = Block.box(7, 0, 7, 9, 16, 9);
    private static final VoxelShape WALL_NORTH = Block.box(7, 0, 0, 9, 16, 9);
    private static final VoxelShape WALL_EAST = Block.box(7, 0, 7, 16, 16, 9);
    private static final VoxelShape WALL_SOUTH = Block.box(7, 0, 7, 9, 16, 16);
    private static final VoxelShape WALL_WEST = Block.box(0, 0, 7, 9, 16, 9);

    private SceneBlockConnections() {}

    public static Map<BlockPos, BlockState> resolve(Map<BlockPos, BlockState> planned, SelectionBox box,
                                                    @Nullable BlockGetter world) {
        return preview(planned, box, world).planned();
    }

    public static Preview preview(Map<BlockPos, BlockState> planned, SelectionBox box, @Nullable BlockGetter world) {
        return new Preview(new Scene(box, planned, world));
    }

    public static final class Preview {
        private final Scene scene;
        private final Map<BlockPos, BlockState> planned;

        private Preview(Scene scene) {
            this.scene = scene;
            this.planned = resolvePlanned(scene);
        }

        public Map<BlockPos, BlockState> planned() {
            return planned;
        }

        /** Update the visible end of a connection on an existing world block without adding it to the plan. */
        public BlockState contextState(BlockPos worldPos, BlockState state) {
            if (planned.isEmpty() || !scene.affectsConnection(worldPos, state)) return state;
            return scene.resolveConnected(worldPos, state);
        }
    }

    private static Map<BlockPos, BlockState> resolvePlanned(Scene scene) {
        var planned = scene.planned;
        var glass = scene.glass;
        var box = scene.box;
        Map<Block, BlockState> fullGlass = new HashMap<>();
        // First seal broken windows. Every replacement presents a full connecting glass face.
        planned.forEach((local, state) -> {
            if (!isGlassPane(state)) return;
            BlockPos pos = box.min().offset(local);
            if (!spansWindow(scene, pos, (IronBarsBlock) state.getBlock())) {
                glass.put(local, fullGlass.computeIfAbsent(state.getBlock(), SceneBlockConnections::fullGlassFor));
            }
        });
        // Compute the arms after all glass replacements are known, including across construction steps.
        planned.forEach((local, state) -> {
            if (!isGlassPane(state) || glass.containsKey(local)) return;
            BlockPos pos = box.min().offset(local);
            IronBarsBlock pane = (IronBarsBlock) state.getBlock();
            BlockState connected = state
                    .setValue(BlockStateProperties.NORTH, connects(scene, pos, Direction.NORTH, pane))
                    .setValue(BlockStateProperties.SOUTH, connects(scene, pos, Direction.SOUTH, pane))
                    .setValue(BlockStateProperties.WEST, connects(scene, pos, Direction.WEST, pane))
                    .setValue(BlockStateProperties.EAST, connects(scene, pos, Direction.EAST, pane));
            if (connected != state) glass.put(local, connected);
        });
        Map<BlockPos, BlockState> resolved = planned;
        if (!glass.isEmpty()) {
            resolved = new HashMap<>(planned);
            resolved.putAll(glass);
        }
        for (var entry : planned.entrySet()) {
            BlockState state = entry.getValue();
            if (!(state.getBlock() instanceof FenceBlock || state.getBlock() instanceof WallBlock)) continue;
            BlockPos local = entry.getKey();
            BlockState connected = scene.resolveConnected(box.min().offset(local), state);
            if (connected != state) {
                if (resolved == planned) resolved = new HashMap<>(planned);
                resolved.put(local, connected);
            }
        }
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

    private static boolean fenceConnects(Scene scene, BlockPos pos, Direction direction, FenceBlock fence) {
        BlockPos neighborPos = pos.relative(direction);
        BlockState neighbor = scene.getBlockState(neighborPos);
        Direction face = direction.getOpposite();
        return fence.connectsTo(neighbor, neighbor.isFaceSturdy(scene, neighborPos, face), face);
    }

    // WallBlock's placement rules also depend on the bottom collision face of the block above.
    private static BlockState wallState(Scene scene, BlockPos pos, BlockState wall, BlockState above) {
        VoxelShape cover = above.getCollisionShape(scene, pos.above()).getFaceShape(Direction.DOWN);
        WallSide north = wallSide(scene, pos, Direction.NORTH, cover, WALL_NORTH);
        WallSide east = wallSide(scene, pos, Direction.EAST, cover, WALL_EAST);
        WallSide south = wallSide(scene, pos, Direction.SOUTH, cover, WALL_SOUTH);
        WallSide west = wallSide(scene, pos, Direction.WEST, cover, WALL_WEST);
        boolean hasNorth = north != WallSide.NONE;
        boolean hasEast = east != WallSide.NONE;
        boolean hasSouth = south != WallSide.NONE;
        boolean hasWest = west != WallSide.NONE;
        boolean isolatedOrAsymmetric = (!hasNorth && !hasEast && !hasSouth && !hasWest)
                || hasNorth != hasSouth || hasEast != hasWest;
        boolean tallStraightPair = (north == WallSide.TALL && south == WallSide.TALL)
                || (east == WallSide.TALL && west == WallSide.TALL);
        boolean post = (above.getBlock() instanceof WallBlock && above.getValue(BlockStateProperties.UP))
                || isolatedOrAsymmetric
                || (!tallStraightPair && (above.is(BlockTags.WALL_POST_OVERRIDE) || covers(cover, WALL_POST)));
        return wall.setValue(BlockStateProperties.NORTH_WALL, north)
                .setValue(BlockStateProperties.EAST_WALL, east)
                .setValue(BlockStateProperties.SOUTH_WALL, south)
                .setValue(BlockStateProperties.WEST_WALL, west)
                .setValue(BlockStateProperties.UP, post);
    }

    private static WallSide wallSide(Scene scene, BlockPos pos, Direction direction, VoxelShape cover, VoxelShape side) {
        BlockPos neighborPos = pos.relative(direction);
        BlockState neighbor = scene.getBlockState(neighborPos);
        Direction face = direction.getOpposite();
        boolean connects = neighbor.is(BlockTags.WALLS) || neighbor.getBlock() instanceof IronBarsBlock
                || (neighbor.getBlock() instanceof FenceGateBlock && FenceGateBlock.connectsToDirection(neighbor, face))
                || (!Block.isExceptionForConnection(neighbor) && neighbor.isFaceSturdy(scene, neighborPos, face));
        if (!connects) return WallSide.NONE;
        return covers(cover, side) ? WallSide.TALL : WallSide.LOW;
    }

    private static boolean covers(VoxelShape cover, VoxelShape part) {
        return !Shapes.joinIsNotEmpty(part, cover, BooleanOp.ONLY_FIRST);
    }

    private static final class Scene implements BlockGetter {
        private final SelectionBox box;
        private final Map<BlockPos, BlockState> planned;
        private final Map<BlockPos, BlockState> glass = new HashMap<>();
        private final Map<BlockPos, BlockState> connections = new HashMap<>();
        private final @Nullable BlockGetter world;

        private Scene(SelectionBox box, Map<BlockPos, BlockState> planned, @Nullable BlockGetter world) {
            this.box = box;
            this.planned = planned;
            this.world = world;
        }

        private boolean affectsConnection(BlockPos pos, BlockState state) {
            Block block = state.getBlock();
            while (block instanceof WallBlock) {
                if (hasHorizontalEdit(pos)) return true;
                pos = pos.above();
                if (hasEdit(pos)) return true;
                block = getBlockState(pos).getBlock();
            }
            return block instanceof FenceBlock && hasHorizontalEdit(pos);
        }

        private boolean hasHorizontalEdit(BlockPos pos) {
            return hasEdit(pos.north()) || hasEdit(pos.east()) || hasEdit(pos.south()) || hasEdit(pos.west());
        }

        private boolean hasEdit(BlockPos worldPos) {
            return box.contains(worldPos) && planned.containsKey(worldPos.subtract(box.min()));
        }

        private BlockState resolveConnected(BlockPos pos, BlockState state) {
            Block block = state.getBlock();
            if (!(block instanceof FenceBlock || block instanceof WallBlock)) return state;
            BlockState cached = connections.get(pos);
            if (cached != null && cached.is(block)) return cached;
            if (block instanceof FenceBlock fence) {
                BlockState connected = state
                        .setValue(BlockStateProperties.NORTH, fenceConnects(this, pos, Direction.NORTH, fence))
                        .setValue(BlockStateProperties.EAST, fenceConnects(this, pos, Direction.EAST, fence))
                        .setValue(BlockStateProperties.SOUTH, fenceConnects(this, pos, Direction.SOUTH, fence))
                        .setValue(BlockStateProperties.WEST, fenceConnects(this, pos, Direction.WEST, fence));
                connections.put(pos.immutable(), connected);
                return connected;
            }
            return resolveWallColumn(pos.immutable(), state);
        }

        private BlockState resolveWallColumn(BlockPos pos, BlockState wall) {
            // A wall reads the geometry of the wall directly above. Resolve stacks top-down so map
            // iteration order cannot change the result, and keep tall stacks off the Java call stack.
            List<BlockState> lowerWalls = null;
            BlockState above = wallAbove(pos);
            while (above.getBlock() instanceof WallBlock && !connections.containsKey(pos.above())) {
                if (lowerWalls == null) lowerWalls = new ArrayList<>();
                lowerWalls.add(wall);
                pos = pos.above();
                wall = above;
                above = wallAbove(pos);
            }
            BlockState connected = wallState(this, pos, wall, above);
            connections.put(pos, connected);
            if (lowerWalls != null) {
                for (int i = lowerWalls.size() - 1; i >= 0; i--) {
                    pos = pos.below();
                    connected = wallState(this, pos, lowerWalls.get(i), connected);
                    connections.put(pos, connected);
                }
            }
            return connected;
        }

        private BlockState wallAbove(BlockPos pos) {
            BlockPos above = pos.above();
            BlockState state = getBlockState(above);
            if (state.getBlock() instanceof FenceBlock) return resolveConnected(above, state);
            return connections.getOrDefault(above, state);
        }

        @Override
        public BlockState getBlockState(BlockPos pos) {
            if (box.contains(pos)) {
                BlockPos local = pos.subtract(box.min());
                BlockState state = glass.get(local);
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
