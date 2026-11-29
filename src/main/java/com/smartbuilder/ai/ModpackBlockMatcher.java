package com.smartbuilder.ai;

import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.DoorBlock;
import net.minecraft.world.level.block.FenceBlock;
import net.minecraft.world.level.block.LeavesBlock;
import net.minecraft.world.level.block.RotatedPillarBlock;
import net.minecraft.world.level.block.SlabBlock;
import net.minecraft.world.level.block.StairBlock;
import net.minecraft.world.level.block.TransparentBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.material.MapColor;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Dynamically scans all registered blocks (Vanilla + any installed Modpack blocks)
 * and matches AI-specified RGB hex colors + material categories to real Minecraft blocks.
 */
public final class ModpackBlockMatcher {

    public enum Scope {
        ALL_MODS,
        VANILLA_ONLY,
        INVENTORY_ONLY;

        public Scope next() {
            return switch (this) {
                case ALL_MODS -> VANILLA_ONLY;
                case VANILLA_ONLY -> INVENTORY_ONLY;
                case INVENTORY_ONLY -> ALL_MODS;
            };
        }
    }

    public enum MaterialCategory {
        STONE,
        WOOD_PLANKS,
        WOOD_LOG,
        PLASTER_OR_WALL,
        ROOF_STAIRS,
        SLAB,
        GLASS,
        LIGHT,
        FENCE,
        DOOR,
        LEAVES,
        ANY;

        public static MaterialCategory parse(String raw) {
            if (raw == null || raw.isBlank()) return ANY;
            String s = raw.trim().toLowerCase(Locale.ROOT);
            if (s.contains("stair") || s.contains("roof")) return ROOF_STAIRS;
            if (s.contains("slab")) return SLAB;
            if (s.contains("log") || s.contains("pillar") || s.contains("frame") || s.contains("bark")) return WOOD_LOG;
            if (s.contains("plank") || s.contains("wood") || s.contains("timber")) return WOOD_PLANKS;
            if (s.contains("glass") || s.contains("window")) return GLASS;
            if (s.contains("light") || s.contains("lamp") || s.contains("lantern") || s.contains("glow")) return LIGHT;
            if (s.contains("fence") || s.contains("railing")) return FENCE;
            if (s.contains("door")) return DOOR;
            if (s.contains("leaf") || s.contains("leaves") || s.contains("foliage")) return LEAVES;
            if (s.contains("plaster") || s.contains("terracotta") || s.contains("concrete") || s.contains("wool") || s.contains("wall")) return PLASTER_OR_WALL;
            if (s.contains("stone") || s.contains("brick") || s.contains("cobble") || s.contains("rock") || s.contains("metal")) return STONE;
            return ANY;
        }
    }

    private record BlockEntry(
            Block block,
            ResourceLocation id,
            boolean isVanilla,
            int r, int g, int b,
            MaterialCategory category
    ) {}

    private static final Map<MaterialCategory, List<BlockEntry>> CATALOG = new EnumMap<>(MaterialCategory.class);
    private static boolean initialized = false;

    private ModpackBlockMatcher() {}

    public static synchronized void ensureInitialized() {
        if (initialized) return;
        for (MaterialCategory cat : MaterialCategory.values()) {
            CATALOG.put(cat, new ArrayList<>());
        }

        for (Block block : BuiltInRegistries.BLOCK) {
            ResourceLocation id = BuiltInRegistries.BLOCK.getKey(block);
            if (id == null || isExcludedBlock(block, id)) continue;

            BlockState state = block.defaultBlockState();
            MapColor mapColor = state.getMapColor(null, null);
            int rgb = mapColor != null ? mapColor.col : 0x808080;
            if (rgb == 0 && !state.is(Blocks.OBSIDIAN) && !id.getPath().contains("black") && !id.getPath().contains("deepslate")) {
                continue;
            }

            int r = (rgb >> 16) & 0xFF;
            int g = (rgb >> 8) & 0xFF;
            int b = rgb & 0xFF;
            boolean isVanilla = "minecraft".equals(id.getNamespace());

            MaterialCategory cat = classifyBlock(block, state, id);
            if (cat == null) continue;

            BlockEntry entry = new BlockEntry(block, id, isVanilla, r, g, b, cat);
            CATALOG.get(cat).add(entry);
            if (isFullSolidCandidate(cat)) {
                CATALOG.get(MaterialCategory.ANY).add(entry);
            }
        }
        initialized = true;
    }

    private static boolean isFullSolidCandidate(MaterialCategory cat) {
        return cat == MaterialCategory.STONE || cat == MaterialCategory.WOOD_PLANKS
                || cat == MaterialCategory.WOOD_LOG || cat == MaterialCategory.PLASTER_OR_WALL;
    }

    private static boolean isExcludedBlock(Block block, ResourceLocation id) {
        String p = id.getPath();
        if (p.contains("air") || p.contains("command") || p.contains("structure") || p.contains("jigsaw")
                || p.contains("barrier") || p.contains("spawner") || p.contains("tnt") || p.contains("bed")
                || p.contains("shulker") || p.contains("infested") || p.contains("ore") || p.contains("piston")
                || p.contains("hopper") || p.contains("chest") || p.contains("furnace") || p.contains("button")
                || p.contains("pressure_plate") || p.contains("sign") || p.contains("banner") || p.contains("coral")
                || p.contains("ice") || p.contains("sand") || p.contains("gravel") || p.contains("powder")
                || p.contains("anvil") || p.contains("sculk") || p.contains("portal") || p.contains("fire")
                || p.contains("water") || p.contains("lava") || p.contains("cake") || p.contains("carpet")
                || p.contains("rail") || p.contains("torch") || p.contains("candle") || p.contains("head")
                || p.contains("skull") || p.contains("sapling") || p.contains("flower") || p.contains("tall_")
                || p.contains("potted_") || p.contains("waxed_") || p.contains("glazed_terracotta")
                || p.contains("farmland") || p.contains("dirt_path") || p.contains("sponge")
                || p.contains("dropper") || p.contains("dispenser") || p.contains("observer")
                || p.contains("repeater") || p.contains("comparator") || p.contains("redstone")
                || p.contains("blueprint_cannon")) {
            return true;
        }
        return !block.defaultBlockState().getFluidState().isEmpty();
    }

    @Nullable
    private static MaterialCategory classifyBlock(Block block, BlockState state, ResourceLocation id) {
        String p = id.getPath();
        if (block instanceof StairBlock) return MaterialCategory.ROOF_STAIRS;
        if (block instanceof SlabBlock) return MaterialCategory.SLAB;
        if (block instanceof FenceBlock) return MaterialCategory.FENCE;
        if (block instanceof DoorBlock) return MaterialCategory.DOOR;
        if (block instanceof LeavesBlock || state.is(BlockTags.LEAVES)) return MaterialCategory.LEAVES;
        if (state.getLightEmission() >= 10 || p.contains("lantern") || p.contains("glowstone") || p.contains("sea_lantern") || p.contains("shroomlight")) {
            return MaterialCategory.LIGHT;
        }
        if (block instanceof TransparentBlock || p.contains("glass")) {
            if (p.contains("pane")) return null; // prefer full glass blocks for clean matching
            return MaterialCategory.GLASS;
        }
        if (state.is(BlockTags.LOGS) || (block instanceof RotatedPillarBlock && (p.contains("log") || p.contains("wood") || p.contains("stem")))) {
            return MaterialCategory.WOOD_LOG;
        }
        if (state.is(BlockTags.PLANKS) || p.contains("planks")) {
            return MaterialCategory.WOOD_PLANKS;
        }
        if (state.canOcclude()) {
            if (p.contains("terracotta") || p.contains("concrete") || p.contains("wool") || p.contains("calcite")
                    || p.contains("quartz") || p.contains("plaster") || p.contains("stucco") || p.contains("sandstone")) {
                return MaterialCategory.PLASTER_OR_WALL;
            }
            if (p.contains("stone") || p.contains("brick") || p.contains("cobble") || p.contains("deepslate")
                    || p.contains("andesite") || p.contains("diorite") || p.contains("granite") || p.contains("tuff")
                    || p.contains("basalt") || p.contains("prismarine") || p.contains("slate") || p.contains("copper")) {
                return MaterialCategory.STONE;
            }
        }
        return null;
    }

    /**
     * Picks up to `topK` closest blocks matching the target hex color & material category.
     */
    public static List<Block> matchBlocks(
            String hexColor,
            MaterialCategory category,
            Scope scope,
            @Nullable Player player,
            int topK
    ) {
        ensureInitialized();
        int[] rgb = parseHexRgb(hexColor);

        Set<Block> inventoryBlocks = null;
        if (scope == Scope.INVENTORY_ONLY && player != null) {
            inventoryBlocks = collectPlayerInventoryBlocks(player);
        }

        List<BlockEntry> pool = new ArrayList<>();
        addFiltered(pool, CATALOG.get(category), scope, inventoryBlocks);

        // Fallback if category pool is empty (e.g. player inventory has no plaster, fall back to planks/stone/any)
        if (pool.isEmpty() && category == MaterialCategory.PLASTER_OR_WALL) {
            addFiltered(pool, CATALOG.get(MaterialCategory.WOOD_PLANKS), scope, inventoryBlocks);
            addFiltered(pool, CATALOG.get(MaterialCategory.STONE), scope, inventoryBlocks);
        }
        if (pool.isEmpty() && isFullSolidCandidate(category)) {
            addFiltered(pool, CATALOG.get(MaterialCategory.ANY), scope, inventoryBlocks);
        }
        if (pool.isEmpty() && scope == Scope.INVENTORY_ONLY) {
            // If inventory has none of that category, fall back gracefully to vanilla
            addFiltered(pool, CATALOG.get(category), Scope.VANILLA_ONLY, null);
        }
        if (pool.isEmpty()) {
            return List.of(defaultFallback(category));
        }

        pool.sort(Comparator.comparingDouble(e -> colorDistanceSq(rgb[0], rgb[1], rgb[2], e.r(), e.g(), e.b())));

        List<Block> results = new ArrayList<>();
        for (int i = 0; i < Math.min(topK, pool.size()); i++) {
            results.add(pool.get(i).block());
        }
        return results;
    }

    public static BlockState resolveState(
            List<Block> candidates,
            boolean variation,
            int x, int y, int z,
            @Nullable Direction facing
    ) {
        if (candidates.isEmpty()) {
            return Blocks.STONE.defaultBlockState();
        }
        int idx = 0;
        if (variation && candidates.size() > 1) {
            int hash = Math.abs((x * 73856093) ^ (y * 19349663) ^ (z * 83492791));
            int roll = hash % 10;
            // 65% primary block, 25% secondary, 10% tertiary for natural weathering
            if (roll >= 9 && candidates.size() >= 3) idx = 2;
            else if (roll >= 6) idx = 1;
        }
        BlockState state = candidates.get(idx).defaultBlockState();
        if (facing != null && facing.getAxis().isHorizontal()) {
            if (state.hasProperty(StairBlock.FACING)) {
                state = state.setValue(StairBlock.FACING, facing);
            } else if (state.hasProperty(DoorBlock.FACING)) {
                state = state.setValue(DoorBlock.FACING, facing);
            }
        }
        return state;
    }

    private static void addFiltered(
            List<BlockEntry> target,
            List<BlockEntry> source,
            Scope scope,
            @Nullable Set<Block> invBlocks
    ) {
        if (source == null) return;
        for (BlockEntry entry : source) {
            if (scope == Scope.VANILLA_ONLY && !entry.isVanilla()) continue;
            if (scope == Scope.INVENTORY_ONLY && invBlocks != null && !invBlocks.contains(entry.block())) continue;
            target.add(entry);
        }
    }

    private static Set<Block> collectPlayerInventoryBlocks(Player player) {
        Set<Block> set = new HashSet<>();
        for (int i = 0; i < player.getInventory().getContainerSize(); i++) {
            ItemStack stack = player.getInventory().getItem(i);
            if (!stack.isEmpty() && stack.getItem() instanceof BlockItem bi) {
                set.add(bi.getBlock());
            }
        }
        return set;
    }

    private static Block defaultFallback(MaterialCategory cat) {
        return switch (cat) {
            case STONE -> Blocks.COBBLESTONE;
            case WOOD_PLANKS -> Blocks.OAK_PLANKS;
            case WOOD_LOG -> Blocks.SPRUCE_LOG;
            case PLASTER_OR_WALL -> Blocks.WHITE_TERRACOTTA;
            case ROOF_STAIRS -> Blocks.SPRUCE_STAIRS;
            case SLAB -> Blocks.SPRUCE_SLAB;
            case GLASS -> Blocks.GLASS;
            case LIGHT -> Blocks.LANTERN;
            case FENCE -> Blocks.OAK_FENCE;
            case DOOR -> Blocks.OAK_DOOR;
            case LEAVES -> Blocks.OAK_LEAVES;
            case ANY -> Blocks.STONE_BRICKS;
        };
    }

    public static int[] parseHexRgb(String hex) {
        if (hex == null) return new int[]{180, 180, 180};
        String s = hex.trim();
        if (s.startsWith("#")) s = s.substring(1);
        if (s.length() == 6) {
            try {
                int v = Integer.parseInt(s, 16);
                return new int[]{(v >> 16) & 0xFF, (v >> 8) & 0xFF, v & 0xFF};
            } catch (NumberFormatException ignored) {}
        }
        return new int[]{180, 180, 180};
    }

    // Weighted perceptual RGB distance (human eye is more sensitive to green/red than blue)
    private static double colorDistanceSq(int r1, int g1, int b1, int r2, int g2, int b2) {
        double dr = r1 - r2;
        double dg = g1 - g2;
        double db = b1 - b2;
        return 2.0 * dr * dr + 4.0 * dg * dg + 3.0 * db * db;
    }
}
