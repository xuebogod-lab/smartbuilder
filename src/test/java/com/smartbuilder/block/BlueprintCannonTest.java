package com.smartbuilder.block;

import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class BlueprintCannonTest {
    @BeforeAll
    static void bootstrap() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @Test
    void reportShowsSeveralShortagesAndPutsTheBlockingItemFirst() {
        var report = CannonSupply.shortages(1 << Direction.EAST.get3DDataValue(),
                Map.of(Items.STONE, 80, Items.GLASS, 3, Items.DIRT, 4, Items.SAND, 20),
                Map.of(Items.STONE, 64, Items.GLASS, 1, Items.DIRT, 4), false, false, Items.GLASS);
        assertEquals(3, report.shortageTypes());
        assertSame(Items.GLASS, report.shortages().getFirst().item());
        assertEquals(1, report.shortages().getFirst().available());
        assertEquals(3, report.shortages().getFirst().needed());
        assertSame(Items.SAND, report.shortages().get(1).item());
        assertSame(Items.STONE, report.shortages().get(2).item());
    }

    @Test
    void journalPreservesEarliestTerrainAndRestoresInReverseOrderAfterReload() {
        var log = new CannonUndoLog();
        var first = new BlockPos(302, 72, -100);
        var second = first.east();
        var terrain = Blocks.OAK_LOG.defaultBlockState().setValue(BlockStateProperties.AXIS, Direction.Axis.X);
        var dirt = Blocks.DIRT.defaultBlockState();
        var stone = Blocks.STONE.defaultBlockState();
        var chest = Blocks.CHEST.defaultBlockState();
        var data = new CompoundTag();
        data.putString("id", "minecraft:chest");
        log.record(first, terrain, dirt, null);
        log.record(first, dirt, stone, null);
        log.record(second, dirt, chest, data);

        var restored = new CannonUndoLog();
        restored.load(log.save());
        assertEquals(second, restored.next().getKey());
        assertTrue(restored.next().getValue().matches(chest, data));
        var modified = data.copy();
        modified.putString("CustomName", "changed");
        assertFalse(restored.next().getValue().matches(chest, modified));
        restored.advance();
        assertEquals(first, restored.next().getKey());
        assertSame(terrain, restored.next().getValue().before());
        assertTrue(restored.next().getValue().matches(stone, null));
        assertFalse(restored.next().getValue().matches(dirt, null));
    }

    @Test
    void menuProgressKeepsBothHalvesOfLargeBuilds() {
        int progress = 164_017;
        assertEquals(progress, BlueprintCannonMenu.combineProgress((short) progress, (short) (progress >>> 16)));
    }
}
