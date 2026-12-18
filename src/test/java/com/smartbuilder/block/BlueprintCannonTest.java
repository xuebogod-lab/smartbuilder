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

import java.util.HashMap;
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
    void reportKeepsEveryShortageUntilItsEntireDemandIsCovered() {
        var needed = Map.of(Items.STONE, 80, Items.GLASS, 3, Items.DIRT, 4, Items.SAND, 20,
                Items.BRICKS, 7, Items.OAK_PLANKS, 12, Items.COBBLESTONE, 15, Items.SANDSTONE, 5);
        var stock = new HashMap<>(Map.of(Items.GLASS, 2));
        var report = CannonSupply.shortages(0, needed, stock, false, false, Items.AIR);
        assertEquals(8, report.shortages().size());
        assertTrue(report.shortages().stream().anyMatch(row -> row.item() == Items.GLASS && row.needed() - row.available() == 1));

        stock.put(Items.GLASS, 3);
        report = CannonSupply.shortages(0, needed, stock, false, false, Items.AIR);
        assertEquals(7, report.shortages().size());
        assertFalse(report.shortages().stream().anyMatch(row -> row.item() == Items.GLASS));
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

    @Test
    void prioritySlotSupplyUsesFallbackMaterialsBeforeReportingShortage() {
        var priorityGroup = java.util.List.of(Items.NETHERITE_BLOCK, Items.POLISHED_DEEPSLATE);

        // 0 primary + ample fallback -> completely supplied!
        var covered = CannonSupply.shortagesWithPriority(
                1, Map.of(), Map.of(priorityGroup, 50),
                Map.of(Items.POLISHED_DEEPSLATE, 64), false, false, Items.AIR);
        assertTrue(covered.shortages().isEmpty());

        // 10 primary + 20 fallback vs 50 needed -> reports 30 available / 50 needed on primary item
        var partial = CannonSupply.shortagesWithPriority(
                1, Map.of(), Map.of(priorityGroup, 50),
                Map.of(Items.NETHERITE_BLOCK, 10, Items.POLISHED_DEEPSLATE, 20), false, false, Items.AIR);
        assertEquals(1, partial.shortages().size());
        assertSame(Items.NETHERITE_BLOCK, partial.shortages().get(0).item());
        assertEquals(30, partial.shortages().get(0).available());
        assertEquals(50, partial.shortages().get(0).needed());
    }
}
