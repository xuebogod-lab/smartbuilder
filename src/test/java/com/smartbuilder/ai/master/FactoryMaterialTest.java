package com.smartbuilder.ai.master;

import com.google.gson.JsonObject;
import com.smartbuilder.ai.ModpackBlockMatcher;
import com.smartbuilder.ai.ModpackBlockMatcher.Scope;
import com.smartbuilder.ai.ModpackBlockMatcher.TextureFeel;
import com.smartbuilder.ai.VoxelScriptEngine.BlockShape;
import com.smartbuilder.ai.VoxelScriptEngine.TaggedVoxel;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import org.junit.jupiter.api.Test;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

class FactoryMaterialTest {
    @Test void factoryPinsSurviveGenericSetAndRepaint() {
        var action = new JsonObject();
        var exact = new JsonObject();
        exact.addProperty("window", "minecraft:light_blue_stained_glass");
        exact.addProperty("light", "minecraft:pearlescent_froglight");
        exact.addProperty("display", "minecraft:raw_iron_block");
        action.add("exact", exact);
        var cells = new HashMap<BlockPos, TaggedVoxel>();
        for (int i = 0; i < 720; i++) {
            cells.put(new BlockPos(i % 32, 5, i / 32), new TaggedVoxel(BlockShape.BLOCK,
                    i < 687 ? "window" : i < 719 ? "light" : "display", null, null, false, false));
        }
        var workshop = new ArchitectWorkshop();
        var draft = workshop.paint("shell", action, cells, Map.of(), new HashMap<>(), Scope.ALL_VANILLA, Set.of());
        assertFalse(draft.report().contains("Unavailable"), draft.report());
        assertEquals(687, draft.blocks().values().stream().filter(s -> s.is(Blocks.LIGHT_BLUE_STAINED_GLASS)).count());
        assertEquals(32, draft.blocks().values().stream().filter(s -> s.is(Blocks.PEARLESCENT_FROGLIGHT)).count());
        assertEquals(1, draft.blocks().values().stream().filter(s -> s.is(Blocks.RAW_IRON_BLOCK)).count());
        exact.remove("window");
        exact.remove("display");
        exact.addProperty("light", "minecraft:sea_lantern");
        var repainted = workshop.paint("shell", action, cells, draft.blocks(), new HashMap<>(), Scope.ALL_VANILLA, Set.of());
        assertEquals(687, repainted.blocks().values().stream().filter(s -> s.is(Blocks.LIGHT_BLUE_STAINED_GLASS)).count());
        assertEquals(32, repainted.blocks().values().stream().filter(s -> s.is(Blocks.SEA_LANTERN)).count());
    }

    @Test void catalogSearchMatchesFactorySet() {
        var q = new JsonObject();
        q.addProperty("shape", "BLOCK");
        q.addProperty("scope", "ALL_VANILLA");
        for (String name : List.of("light_blue_stained_glass", "pearlescent_froglight", "raw_iron_block")) {
            q.addProperty("query", "minecraft:" + name);
            assertTrue(ArchitectWorkshop.find(q, Scope.ALL_VANILLA, Set.of()).contains("minecraft:" + name));
        }
    }

    @Test void panesAndScopeStillMatter() {
        var allowed = ModpackBlockMatcher.buildingMaterials(BlockShape.BLOCK, Scope.ACQUIRED,
                Set.of(Blocks.GLASS, Blocks.GLASS_PANE, Blocks.STONE_STAIRS));
        assertEquals(List.of(Blocks.GLASS), allowed);
    }

    private List<Block> select(String part, String color, TextureFeel feel) {
        return ModpackBlockMatcher.matchCoherentFamilyForTag(part, Set.of(BlockShape.BLOCK), color,
                feel, Scope.ALL_VANILLA, true, Set.of()).blocksByShape().get(BlockShape.BLOCK);
    }

    @Test void matchByPurposeEvenWithoutPins() {
        var glass = select("window", "#A89880", TextureFeel.GLASS);
        assertFalse(glass.isEmpty());
        assertTrue(ModpackBlockMatcher.buildingMaterials(BlockShape.GLASS, Scope.ALL_VANILLA, Set.of()).containsAll(glass));
        var lamps = select("floor_light", "#a99d85", TextureFeel.ANY);
        assertFalse(lamps.isEmpty());
        assertTrue(lamps.stream().allMatch(b -> b.defaultBlockState().getLightEmission() > 0));
        for (var scope : List.of(Scope.ALL_VANILLA, Scope.ALL_MODPACK, Scope.ACQUIRED)) {
            var pool = Set.<Block>of(Blocks.RAW_IRON_BLOCK, Blocks.DEEPSLATE_REDSTONE_ORE,
                    Blocks.DEEPSLATE_COPPER_ORE, Blocks.GLOWSTONE, Blocks.STONE_BRICKS);
            for (String color : List.of("#704637", "#a99d85", "#59636a")) {
                var blocks = ModpackBlockMatcher.matchCoherentFamilyForTag("roof", Set.of(BlockShape.BLOCK),
                        color, TextureFeel.STONE, scope, true, pool).blocksByShape().get(BlockShape.BLOCK);
                assertFalse(blocks.isEmpty());
                for (var block : blocks) assertTrue(block == Blocks.STONE_BRICKS || !pool.contains(block), block::toString);
            }
        }
    }
}
