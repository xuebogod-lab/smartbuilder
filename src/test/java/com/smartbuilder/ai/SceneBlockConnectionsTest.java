package com.smartbuilder.ai;

import com.smartbuilder.data.SelectionBox;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.Holder;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.Bootstrap;
import net.minecraft.tags.BlockTags;
import net.minecraft.tags.TagKey;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.level.block.state.properties.WallSide;
import net.minecraft.world.level.material.FluidState;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SceneBlockConnectionsTest {
    private static final BlockPos ORIGIN = new BlockPos(100, 64, -95);
    private static final SelectionBox BOX = new SelectionBox(ORIGIN, ORIGIN.offset(6, 4, 6));

    private static Map<TagKey<Block>, List<Holder<Block>>> originalTags;

    @BeforeAll
    static void bootstrapBlocks() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        var registry = BuiltInRegistries.BLOCK;
        originalTags = new HashMap<>();
        registry.getTags().forEach(entry -> originalTags.put(entry.getFirst(), entry.getSecond().stream().toList()));
        // A standalone JUnit run does not load the world's datapack tags.
        var tags = new HashMap<>(originalTags);
        tags.put(BlockTags.FENCES, List.of(Blocks.OAK_FENCE.builtInRegistryHolder(),
                Blocks.SPRUCE_FENCE.builtInRegistryHolder(), Blocks.NETHER_BRICK_FENCE.builtInRegistryHolder()));
        tags.put(BlockTags.WOODEN_FENCES, List.of(Blocks.OAK_FENCE.builtInRegistryHolder(),
                Blocks.SPRUCE_FENCE.builtInRegistryHolder()));
        tags.put(BlockTags.WALLS, List.of(Blocks.COBBLESTONE_WALL.builtInRegistryHolder(),
                Blocks.STONE_BRICK_WALL.builtInRegistryHolder()));
        registry.bindTags(tags);
    }

    @AfterAll
    static void restoreTags() {
        if (originalTags != null) BuiltInRegistries.BLOCK.bindTags(originalTags);
    }

    @Test
    void framedPanesConnectAcrossTheFinalWindowRow() {
        BlockPos first = new BlockPos(2, 2, 3);
        BlockPos second = first.east();
        var pane = Blocks.GLASS_PANE.defaultBlockState();
        var plan = Map.of(first.west(), Blocks.STONE_BRICKS.defaultBlockState(), first, pane, second, pane,
                second.east(), Blocks.OAK_LOG.defaultBlockState(), first.north(), Blocks.OAK_TRAPDOOR.defaultBlockState());

        var resolved = SceneBlockConnections.resolve(plan, BOX, null);
        for (BlockPos pos : new BlockPos[]{first, second}) {
            BlockState window = resolved.get(pos);
            assertSame(Blocks.GLASS_PANE, window.getBlock());
            assertTrue(window.getValue(BlockStateProperties.WEST));
            assertTrue(window.getValue(BlockStateProperties.EAST));
            assertFalse(window.getValue(BlockStateProperties.NORTH));
            assertFalse(window.getValue(BlockStateProperties.SOUTH));
        }
        assertSame(pane, plan.get(first));
    }

    @Test
    void thinJambsAndFreeEndsUseFullGlassWithTheSameColor() {
        BlockPos first = new BlockPos(2, 2, 3);
        BlockPos second = first.south();
        var pane = Blocks.BLUE_STAINED_GLASS_PANE.defaultBlockState();
        var frame = Blocks.STONE_BRICKS.defaultBlockState();
        var shutter = Blocks.OAK_TRAPDOOR.defaultBlockState()
                .setValue(BlockStateProperties.OPEN, true)
                .setValue(BlockStateProperties.HORIZONTAL_FACING, Direction.EAST);
        var plan = Map.of(first.north(), frame, first, pane, second, pane, second.south(), shutter,
                first.east(), Blocks.OAK_SLAB.defaultBlockState());

        var resolved = SceneBlockConnections.resolve(plan, BOX, null);
        assertSame(Blocks.BLUE_STAINED_GLASS, resolved.get(second).getBlock());
        assertTrue(resolved.get(first).getValue(BlockStateProperties.NORTH));
        assertTrue(resolved.get(first).getValue(BlockStateProperties.SOUTH));
        assertSame(shutter, resolved.get(second.south()));
    }

    @Test
    void panesCanUseRealWallButExplicitAirTakesPrecedence() {
        BlockPos panePos = new BlockPos(0, 2, 2);
        BlockPos east = panePos.east();
        var frame = Blocks.STONE.defaultBlockState();
        var world = new TestWorld(Map.of(ORIGIN.offset(panePos.west()), frame, ORIGIN.offset(east), frame));
        var pane = Blocks.GLASS_PANE.defaultBlockState();
        var air = Blocks.AIR.defaultBlockState();

        var connected = SceneBlockConnections.resolve(Map.of(panePos, pane), BOX, world).get(panePos);
        assertTrue(connected.getValue(BlockStateProperties.WEST));
        assertTrue(connected.getValue(BlockStateProperties.EAST));
        var cutout = SceneBlockConnections.resolve(Map.of(panePos, pane, east, air), BOX, world);
        assertSame(Blocks.GLASS, cutout.get(panePos).getBlock());
        assertSame(air, cutout.get(east));
    }

    @Test
    void fencesJoinCompatibleMaterialsAndOnlyTheAlignedGate() {
        BlockPos first = new BlockPos(2, 2, 3);
        var oak = Blocks.OAK_FENCE.defaultBlockState().setValue(BlockStateProperties.WATERLOGGED, true);
        var spruce = Blocks.SPRUCE_FENCE.defaultBlockState();
        var gate = Blocks.OAK_FENCE_GATE.defaultBlockState()
                .setValue(BlockStateProperties.HORIZONTAL_FACING, Direction.EAST);
        var plan = Map.of(first, oak, first.east(), spruce, first.west(), Blocks.NETHER_BRICK_FENCE.defaultBlockState(),
                first.north(), gate, first.south(), gate.setValue(BlockStateProperties.HORIZONTAL_FACING, Direction.SOUTH),
                first.offset(2, 0, 0), Blocks.STONE.defaultBlockState());

        var resolved = SceneBlockConnections.resolve(plan, BOX, null);
        var firstFence = resolved.get(first);
        assertTrue(firstFence.getValue(BlockStateProperties.EAST));
        assertTrue(firstFence.getValue(BlockStateProperties.NORTH));
        assertFalse(firstFence.getValue(BlockStateProperties.SOUTH));
        assertFalse(firstFence.getValue(BlockStateProperties.WEST));
        assertTrue(firstFence.getValue(BlockStateProperties.WATERLOGGED));
        assertTrue(resolved.get(first.east()).getValue(BlockStateProperties.WEST));
        assertTrue(resolved.get(first.east()).getValue(BlockStateProperties.EAST));
        assertSame(oak, plan.get(first));
    }

    @Test
    void fencesConnectAcrossTheWorldBoundaryAndExplicitAirBreaksTheConnection() {
        BlockPos first = new BlockPos(0, 2, 3);
        BlockPos existing = ORIGIN.offset(first.west());
        var oak = Blocks.OAK_FENCE.defaultBlockState();
        var spruce = Blocks.SPRUCE_FENCE.defaultBlockState();
        var world = new TestWorld(Map.of(existing, spruce, ORIGIN.offset(first), oak));
        var plan = Map.of(first, oak);

        var preview = SceneBlockConnections.preview(plan, BOX, world);
        assertTrue(preview.planned().get(first).getValue(BlockStateProperties.WEST));
        assertTrue(preview.contextState(existing, spruce).getValue(BlockStateProperties.EAST));
        assertSame(Blocks.AIR.defaultBlockState(), preview.contextState(existing, Blocks.AIR.defaultBlockState()));
        assertEquals(plan.keySet(), preview.planned().keySet());
        assertSame(preview.planned().get(first), SceneBlockConnections.resolve(plan, BOX, world).get(first));

        var cut = SceneBlockConnections.preview(Map.of(first, Blocks.AIR.defaultBlockState()), BOX, world);
        var connectedSpruce = spruce.setValue(BlockStateProperties.EAST, true);
        assertFalse(cut.contextState(existing, connectedSpruce).getValue(BlockStateProperties.EAST));
        assertTrue(cut.planned().get(first).isAir());
    }

    @Test
    void wallRowsUseLowSidesAndPostsAtEndsOrCorners() {
        BlockPos middle = new BlockPos(2, 2, 3);
        var cobble = Blocks.COBBLESTONE_WALL.defaultBlockState();
        var bricks = Blocks.STONE_BRICK_WALL.defaultBlockState();
        var plan = Map.of(middle, cobble, middle.west(), bricks, middle.east(), cobble, middle.west().south(), bricks);

        var resolved = SceneBlockConnections.resolve(plan, BOX, null);
        var straight = resolved.get(middle);
        assertEquals(WallSide.LOW, straight.getValue(BlockStateProperties.WEST_WALL));
        assertEquals(WallSide.LOW, straight.getValue(BlockStateProperties.EAST_WALL));
        assertEquals(WallSide.NONE, straight.getValue(BlockStateProperties.NORTH_WALL));
        assertFalse(straight.getValue(BlockStateProperties.UP));
        assertTrue(resolved.get(middle.east()).getValue(BlockStateProperties.UP));
        var corner = resolved.get(middle.west());
        assertEquals(WallSide.LOW, corner.getValue(BlockStateProperties.EAST_WALL));
        assertEquals(WallSide.LOW, corner.getValue(BlockStateProperties.SOUTH_WALL));
        assertTrue(corner.getValue(BlockStateProperties.UP));
    }

    @Test
    void wallSidesBecomeTallWithOverheadCover() {
        BlockPos middle = new BlockPos(2, 2, 3);
        var wall = Blocks.COBBLESTONE_WALL.defaultBlockState().setValue(BlockStateProperties.WATERLOGGED, true);
        var stone = Blocks.STONE.defaultBlockState();
        var world = new TestWorld(Map.of(ORIGIN.offset(middle.above()), stone));
        var plan = Map.of(middle, wall, middle.west(), wall, middle.east(), wall);
        var covered = SceneBlockConnections.resolve(plan, BOX, world).get(middle);
        assertEquals(WallSide.TALL, covered.getValue(BlockStateProperties.EAST_WALL));
        assertEquals(WallSide.TALL, covered.getValue(BlockStateProperties.WEST_WALL));
        assertFalse(covered.getValue(BlockStateProperties.UP));
        assertTrue(covered.getValue(BlockStateProperties.WATERLOGGED));

        var openPlan = new HashMap<>(plan);
        openPlan.put(middle.above(), Blocks.AIR.defaultBlockState());
        assertEquals(WallSide.LOW,
                SceneBlockConnections.resolve(openPlan, BOX, world).get(middle).getValue(BlockStateProperties.EAST_WALL));
    }

    @Test
    void stackedWallsUseTheResolvedGeometryOfTheWallAbove() {
        BlockPos lower = new BlockPos(2, 2, 3);
        BlockPos upper = lower.above();
        var wall = Blocks.COBBLESTONE_WALL.defaultBlockState();
        var plan = new LinkedHashMap<BlockPos, BlockState>();
        plan.put(lower, wall);
        plan.put(upper, wall);
        plan.put(lower.west(), wall);
        plan.put(lower.east(), wall);
        plan.put(upper.east(), wall);

        var resolved = SceneBlockConnections.resolve(plan, BOX, null);
        var lowerWall = resolved.get(lower);
        assertEquals(WallSide.TALL, lowerWall.getValue(BlockStateProperties.EAST_WALL));
        assertEquals(WallSide.LOW, lowerWall.getValue(BlockStateProperties.WEST_WALL));
        assertTrue(lowerWall.getValue(BlockStateProperties.UP));
    }

    private record TestWorld(Map<BlockPos, BlockState> blocks) implements BlockGetter {
        @Override
        public BlockState getBlockState(BlockPos pos) {
            return blocks.getOrDefault(pos, Blocks.AIR.defaultBlockState());
        }

        @Override
        public FluidState getFluidState(BlockPos pos) {
            return getBlockState(pos).getFluidState();
        }

        @Override
        public BlockEntity getBlockEntity(BlockPos pos) {
            return null;
        }

        @Override
        public int getHeight() {
            return 384;
        }

        @Override
        public int getMinBuildHeight() {
            return -64;
        }
    }
}
