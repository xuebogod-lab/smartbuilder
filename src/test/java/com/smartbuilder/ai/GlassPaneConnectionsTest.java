package com.smartbuilder.ai;

import com.smartbuilder.data.SelectionBox;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.level.material.FluidState;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

class GlassPaneConnectionsTest {
    private static final BlockPos ORIGIN = new BlockPos(100, 64, -95);
    private static final SelectionBox BOX = new SelectionBox(ORIGIN, ORIGIN.offset(6, 4, 6));

    @Test
    void framedPanesConnectAcrossTheFinalWindowRow() {
        BlockPos first = new BlockPos(2, 2, 3);
        BlockPos second = first.east();
        var pane = Blocks.GLASS_PANE.defaultBlockState();
        var plan = Map.of(first.west(), Blocks.STONE_BRICKS.defaultBlockState(), first, pane, second, pane,
                second.east(), Blocks.OAK_LOG.defaultBlockState(), first.north(), Blocks.OAK_TRAPDOOR.defaultBlockState());

        var resolved = GlassPaneConnections.resolve(plan, BOX, null);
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

        var resolved = GlassPaneConnections.resolve(plan, BOX, null);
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

        var connected = GlassPaneConnections.resolve(Map.of(panePos, pane), BOX, world).get(panePos);
        assertTrue(connected.getValue(BlockStateProperties.WEST));
        assertTrue(connected.getValue(BlockStateProperties.EAST));
        var cutout = GlassPaneConnections.resolve(Map.of(panePos, pane, east, air), BOX, world);
        assertSame(Blocks.GLASS, cutout.get(panePos).getBlock());
        assertSame(air, cutout.get(east));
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
