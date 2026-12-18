package com.smartbuilder.data;

import com.smartbuilder.data.MaterialSlotRule.SlotMode;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.nbt.NbtOps;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.level.block.state.properties.Half;
import net.minecraft.world.level.block.state.properties.SlabType;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

class BlueprintMaterialEditorTest {

    @BeforeAll
    static void bootstrap() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @Test
    void priorityAlternateRandomAndEmptySlotRulesResolveAccuratelyAndSurviveNbt() {
        BlueprintData base = new BlueprintData(
                "Fortress",
                new BlockPos(0, 64, 0),
                8, 4, 4,
                List.of(
                        // 0, 1: PRIORITY stairs -> should keep facing/half and expose both candidates in order
                        new BlueprintData.BlockChange(0, 0, 0, "minecraft:oak_stairs[facing=east,half=top,shape=straight,waterlogged=false]"),
                        new BlueprintData.BlockChange(1, 0, 0, "minecraft:oak_stairs[facing=west,half=bottom,shape=straight,waterlogged=false]"),
                        // 2, 3, 4: ALTERNATE walls -> stone_bricks, mossy_stone_bricks, stone_bricks
                        new BlueprintData.BlockChange(2, 0, 0, "minecraft:netherite_block"),
                        new BlueprintData.BlockChange(3, 0, 0, "minecraft:netherite_block"),
                        new BlueprintData.BlockChange(4, 0, 0, "minecraft:netherite_block"),
                        // 5: EMPTY slot -> skipped, but slot stays in summary!
                        new BlueprintData.BlockChange(5, 0, 0, "minecraft:beacon"),
                        // 6..15: RANDOM floor -> mixes cobblestone & andesite deterministically
                        new BlueprintData.BlockChange(0, 1, 0, "minecraft:dirt"),
                        new BlueprintData.BlockChange(1, 1, 0, "minecraft:dirt"),
                        new BlueprintData.BlockChange(2, 1, 0, "minecraft:dirt"),
                        new BlueprintData.BlockChange(3, 1, 0, "minecraft:dirt"),
                        new BlueprintData.BlockChange(4, 1, 0, "minecraft:dirt"),
                        new BlueprintData.BlockChange(5, 1, 0, "minecraft:dirt"),
                        new BlueprintData.BlockChange(6, 1, 0, "minecraft:dirt"),
                        new BlueprintData.BlockChange(7, 1, 0, "minecraft:dirt")
                )
        );

        Map<String, MaterialSlotRule> rules = Map.of(
                "minecraft:oak_stairs", new MaterialSlotRule(SlotMode.PRIORITY, List.of("minecraft:stone_brick_stairs", "minecraft:cobblestone_stairs")),
                "minecraft:netherite_block", new MaterialSlotRule(SlotMode.ALTERNATE, List.of("minecraft:stone_bricks", "minecraft:mossy_stone_bricks")),
                "minecraft:beacon", new MaterialSlotRule(SlotMode.PRIORITY, List.of()),
                "minecraft:dirt", new MaterialSlotRule(SlotMode.RANDOM, List.of("minecraft:cobblestone", "minecraft:andesite"))
        );

        BlueprintData edited = BlueprintMaterialEditor.applyMaterialRules(base, rules);
        // Round-trip through BlueprintData.CODEC (both NBT persistence & Forge network)
        var tag = BlueprintData.CODEC.encodeStart(NbtOps.INSTANCE, edited).result().orElseThrow();
        BlueprintData restored = BlueprintData.CODEC.parse(NbtOps.INSTANCE, tag).result().orElseThrow();
        assertEquals(edited, restored);

        // Empty slot is preserved in summary with 0 candidates
        var summary = BlueprintMaterialEditor.summarize(restored, restored.materialRules());
        var beaconSlot = summary.stream().filter(s -> s.originalId().equals("minecraft:beacon")).findFirst().orElseThrow();
        assertTrue(beaconSlot.isEmpty());
        assertEquals(1, beaconSlot.count());

        var plan = BlueprintMaterialEditor.compilePlan(restored);

        // PRIORITY preserves stair properties on ALL candidates in priority order
        var p0 = plan.resolve(0);
        assertFalse(p0.skip());
        assertEquals(SlotMode.PRIORITY, p0.mode());
        assertEquals(2, p0.candidates().size());
        assertSame(Blocks.STONE_BRICK_STAIRS, p0.candidates().get(0).getBlock());
        assertEquals(Direction.EAST, p0.candidates().get(0).getValue(BlockStateProperties.HORIZONTAL_FACING));
        assertEquals(Half.TOP, p0.candidates().get(0).getValue(BlockStateProperties.HALF));
        assertSame(Blocks.COBBLESTONE_STAIRS, p0.candidates().get(1).getBlock());
        assertEquals(Direction.EAST, p0.candidates().get(1).getValue(BlockStateProperties.HORIZONTAL_FACING));
        assertEquals(Half.TOP, p0.candidates().get(1).getValue(BlockStateProperties.HALF));

        // ALTERNATE cycles 0 -> 1 -> 0
        assertSame(Blocks.STONE_BRICKS, plan.resolve(2).primaryState().getBlock());
        assertSame(Blocks.MOSSY_STONE_BRICKS, plan.resolve(3).primaryState().getBlock());
        assertSame(Blocks.STONE_BRICKS, plan.resolve(4).primaryState().getBlock());

        // EMPTY slot skips placement
        assertTrue(plan.resolve(5).skip());
        assertNull(plan.resolvePreviewState(5));

        // RANDOM produces deterministic mix of candidates
        Set<Block> randomBlocks = new HashSet<>();
        for (int i = 6; i <= 13; i++) {
            Block b = plan.resolve(i).primaryState().getBlock();
            assertTrue(b == Blocks.COBBLESTONE || b == Blocks.ANDESITE);
            randomBlocks.add(b);
        }
        assertEquals(2, randomBlocks.size(), "Random mode should mix both candidates across positions");
    }

    @Test
    void replacingStairsOrSlabsWithIncompatibleBlockFallsBackCleanly() {
        BlockState oakSlabTop = Blocks.OAK_SLAB.defaultBlockState().setValue(BlockStateProperties.SLAB_TYPE, SlabType.TOP);
        BlockState stoneSlab = BlueprintMaterialEditor.replaceBlockState(oakSlabTop, Blocks.COBBLESTONE_SLAB);
        assertSame(Blocks.COBBLESTONE_SLAB, stoneSlab.getBlock());
        assertEquals(SlabType.TOP, stoneSlab.getValue(BlockStateProperties.SLAB_TYPE));

        BlockState solidCube = BlueprintMaterialEditor.replaceBlockState(oakSlabTop, Blocks.STONE);
        assertSame(Blocks.STONE, solidCube.getBlock());
    }

    @Test
    void resolvesOnlyPlaceableBlocksFromItemStacks() {
        assertSame(Blocks.STONE, BlueprintMaterialEditor.resolveBlockFromItem(new ItemStack(Items.STONE)));
        assertSame(Blocks.OAK_STAIRS, BlueprintMaterialEditor.resolveBlockFromItem(new ItemStack(Items.OAK_STAIRS)));
        assertNull(BlueprintMaterialEditor.resolveBlockFromItem(new ItemStack(Items.DIAMOND_SWORD)));
        assertNull(BlueprintMaterialEditor.resolveBlockFromItem(ItemStack.EMPTY));
    }

    @Test
    void sanitizeRulesDropsDefaultRulesAndPreservesEmptyAndMultiMaterialRules() {
        Map<String, MaterialSlotRule> clean = BlueprintMaterialEditor.sanitizeRules(Map.of(
                "minecraft:stone", new MaterialSlotRule(SlotMode.PRIORITY, List.of("minecraft:stone")),
                "minecraft:not_a_real_block", new MaterialSlotRule(SlotMode.PRIORITY, List.of("minecraft:dirt")),
                "minecraft:beacon", new MaterialSlotRule(SlotMode.PRIORITY, List.of()),
                "minecraft:gold_block", new MaterialSlotRule(SlotMode.RANDOM, List.of("minecraft:oak_planks", "minecraft:air", "minecraft:spruce_planks"))
        ));
        assertFalse(clean.containsKey("minecraft:stone"));
        assertFalse(clean.containsKey("minecraft:not_a_real_block"));
        assertEquals(List.of(), clean.get("minecraft:beacon").candidates());
        assertEquals(SlotMode.RANDOM, clean.get("minecraft:gold_block").mode());
        assertEquals(List.of("minecraft:oak_planks", "minecraft:spruce_planks"), clean.get("minecraft:gold_block").candidates());
    }

    @Test
    void miniSceneOcclusionCullingHidesInteriorButRevealsSlicedTopLayer() {
        Map<BlockPos, BlockState> cube = new java.util.HashMap<>();
        BlockState stone = Blocks.STONE.defaultBlockState();
        for (int x = 0; x < 3; x++) {
            for (int y = 0; y < 3; y++) {
                for (int z = 0; z < 3; z++) {
                    cube.put(new BlockPos(x, y, z), stone);
                }
            }
        }
        var fullVisible = com.smartbuilder.client.MiniSceneViewportRenderer.cullOccluded(cube, 2);
        assertEquals(26, fullVisible.size(), "Center block (1,1,1) of 3x3x3 solid cube should be occluded");
        assertTrue(fullVisible.stream().noneMatch(v -> v.x() == 1 && v.y() == 1 && v.z() == 1));

        var slicedVisible = com.smartbuilder.client.MiniSceneViewportRenderer.cullOccluded(cube, 1);
        assertEquals(18, slicedVisible.size(), "Slicing at y=1 must expose center block (1,1,1) top face");
        assertTrue(slicedVisible.stream().anyMatch(v -> v.x() == 1 && v.y() == 1 && v.z() == 1));
    }
}
