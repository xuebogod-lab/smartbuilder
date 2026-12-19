package com.smartbuilder.ai;

import com.google.gson.JsonParser;
import com.smartbuilder.ai.VoxelScriptEngine.BlockShape;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.Registries;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.tags.BlockTags;
import net.minecraft.tags.TagKey;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.EmptyBlockGetter;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.CarpetBlock;
import net.minecraft.world.level.block.ChainBlock;
import net.minecraft.world.level.block.DoorBlock;
import net.minecraft.world.level.block.EntityBlock;
import net.minecraft.world.level.block.FenceBlock;
import net.minecraft.world.level.block.FlowerPotBlock;
import net.minecraft.world.level.block.IronBarsBlock;
import net.minecraft.world.level.block.LanternBlock;
import net.minecraft.world.level.block.LeavesBlock;
import net.minecraft.world.level.block.RotatedPillarBlock;
import net.minecraft.world.level.block.SlabBlock;
import net.minecraft.world.level.block.StairBlock;
import net.minecraft.world.level.block.TransparentBlock;
import net.minecraft.world.level.block.TrapDoorBlock;
import net.minecraft.world.level.block.WallBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.level.block.state.properties.DoubleBlockHalf;
import net.minecraft.world.level.block.state.properties.Half;
import net.minecraft.world.level.block.state.properties.SlabType;
import net.minecraft.world.level.material.MapColor;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.io.InputStreamReader;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Dynamically scans all registered blocks (Vanilla + any installed Modpack blocks),
 * indexed strictly by universal Minecraft geometry (BlockShape) + material texture feel + RGB color.
 */
public final class ModpackBlockMatcher {

    public enum Scope {
        SURVIVAL,
        ALL_VANILLA,
        ALL_MODPACK,
        NATURAL,
        ACQUIRED;

        @Nullable
        public static Scope parse(String name) {
            try {
                return valueOf(name.trim().toUpperCase(Locale.ROOT));
            } catch (IllegalArgumentException ignored) {
                return null;
            }
        }

        public Scope next() {
            return switch (this) {
                case SURVIVAL -> ALL_VANILLA;
                case ALL_VANILLA -> ALL_MODPACK;
                case ALL_MODPACK, NATURAL, ACQUIRED -> SURVIVAL;
            };
        }
    }

    public enum TextureFeel {
        STONE,
        WOOD,
        PLASTER,
        METAL,
        GLASS,
        LEAVES,
        WOOL,
        ANY;

        public static TextureFeel parse(String raw) {
            if (raw == null || raw.isBlank()) return ANY;
            String s = raw.trim().toLowerCase(Locale.ROOT);
            if (s.contains("wood") || s.contains("plank") || s.contains("log") || s.contains("timber")) return WOOD;
            if (s.contains("stone") || s.contains("brick") || s.contains("cobble") || s.contains("rock") || s.contains("slate")) return STONE;
            if (s.contains("plaster") || s.contains("terracotta") || s.contains("concrete") || s.contains("stucco") || s.contains("clay")) return PLASTER;
            if (s.contains("metal") || s.contains("iron") || s.contains("copper") || s.contains("brass") || s.contains("steel")) return METAL;
            if (s.contains("glass") || s.contains("window")) return GLASS;
            if (s.contains("leaf") || s.contains("leaves") || s.contains("foliage")) return LEAVES;
            if (s.contains("wool") || s.contains("carpet") || s.contains("cloth")) return WOOL;
            return ANY;
        }
    }

    record BlockEntry(
            Block block,
            ResourceLocation id,
            String familyKey,
            boolean isVanilla,
            int r, int g, int b,
            BlockShape shape,
            TextureFeel feel
    ) {}

    public record TagMaterialSelection(
            String partTag,
            String familyKey,
            Map<BlockShape, List<Block>> blocksByShape,
            boolean approximateColor,
            Set<BlockShape> scopeFallbacks,
            String provenanceNote
    ) {}

    private static final Map<BlockShape, List<BlockEntry>> BY_SHAPE = new EnumMap<>(BlockShape.class);
    private static final Map<BlockShape, List<BlockEntry>> EXTENDED_BY_SHAPE = new EnumMap<>(BlockShape.class);
    private static final ResourceLocation NATURAL_PALETTE_ID = ResourceLocation.fromNamespaceAndPath("smartbuilder", "natural_palette");
    private static final TagKey<Block> NATURAL_PALETTE = TagKey.create(Registries.BLOCK, NATURAL_PALETTE_ID);
    private static final Set<ResourceLocation> BUILTIN_NATURAL = loadNaturalBlockIds();
    private static boolean initialized = false;

    private static Set<ResourceLocation> loadNaturalBlockIds() {
        // Match against the bundled IDs before vanilla/NeoForge has synchronized block tags.
        String path = "/data/smartbuilder/tags/block/natural_palette.json";
        try (var reader = new InputStreamReader(ModpackBlockMatcher.class.getResourceAsStream(path), StandardCharsets.UTF_8)) {
            Set<ResourceLocation> ids = new HashSet<>();
            for (var value : JsonParser.parseReader(reader).getAsJsonObject().getAsJsonArray("values")) {
                ids.add(ResourceLocation.parse(value.getAsString()));
            }
            return Set.copyOf(ids);
        } catch (IOException error) {
            throw new UncheckedIOException("Could not load the natural block palette", error);
        }
    }

    public static boolean isNaturalBlock(Block block) {
        return BUILTIN_NATURAL.contains(BuiltInRegistries.BLOCK.getKey(block)) || block.defaultBlockState().is(NATURAL_PALETTE);
    }

    private ModpackBlockMatcher() {}

    private static java.util.Iterator<Block> pending;
    // Resolve tags and mod collision shapes once per index generation, on the loading thread.
    private static final Set<Block> resources = java.util.concurrent.ConcurrentHashMap.newKeySet();
    private static final Set<Block> glassCubes = java.util.concurrent.ConcurrentHashMap.newKeySet();

    public static synchronized void invalidateTags() {
        initialized = false;
        pending = null;
    }

    public static synchronized void ensureInitialized() {
        advanceIndex(Long.MAX_VALUE);
    }

    // Client ticks warm the index in slices. An early tool call can finish it immediately.
    static synchronized boolean advanceIndex(long deadline) {
        if (initialized) return true;
        if (pending == null) {
            resources.clear();
            glassCubes.clear();
            for (BlockShape shape : BlockShape.values()) {
                BY_SHAPE.put(shape, new ArrayList<>());
                EXTENDED_BY_SHAPE.put(shape, new ArrayList<>());
            }
            pending = BuiltInRegistries.BLOCK.iterator();
        }
        while (pending.hasNext()) {
            Block block = pending.next();
            try {
                register(block);
            } catch (RuntimeException ex) {
                com.mojang.logging.LogUtils.getLogger().warn("Skipping incompatible material {}", BuiltInRegistries.BLOCK.getKey(block), ex);
            }
            if (System.nanoTime() >= deadline) return false;
        }
        pending = null;
        initialized = true;
        return true;
    }

    private static void register(Block block) {
        ResourceLocation id = BuiltInRegistries.BLOCK.getKey(block);
        if (id == null) return;

        BlockState state = block.defaultBlockState();
        BlockShape shape = detectShape(block, state, id);
        if (shape == null) return;

        MapColor mapColor = state.getMapColor(EmptyBlockGetter.INSTANCE, BlockPos.ZERO);
        int rgb = mapColor != null ? mapColor.col : 0x808080;
        if (rgb == 0 && !state.is(Blocks.OBSIDIAN) && !id.getPath().contains("black") && !id.getPath().contains("deepslate")) {
            rgb = 0x555555;
        }

        int r = (rgb >> 16) & 0xFF;
        int g = (rgb >> 8) & 0xFF;
        int b = rgb & 0xFF;
        boolean isVanilla = "minecraft".equals(id.getNamespace());
        TextureFeel feel = detectTextureFeel(block, state, id);
        String familyKey = extractMaterialFamily(id);

        var entry = new BlockEntry(block, id, familyKey, isVanilla, r, g, b, shape, feel);
        if ((shape == BlockShape.BLOCK || shape == BlockShape.PILLAR) && isResource(entry)) resources.add(block);
        if (shape == BlockShape.GLASS && feel == TextureFeel.GLASS && canPin(entry)
                && Block.isShapeFullBlock(state.getCollisionShape(EmptyBlockGetter.INSTANCE, BlockPos.ZERO))) {
            glassCubes.add(block);
        }
        index(EXTENDED_BY_SHAPE, entry);
        if (!isExcludedBlock(block, id) || (shape == BlockShape.BLOCK && luminous(entry)
                && (id.getPath().endsWith("_froglight") || block == Blocks.SHROOMLIGHT || block == Blocks.GLOWSTONE)
                && state.getFluidState().isEmpty() && canPin(entry))) {
            index(BY_SHAPE, entry);
        }
    }

    private static void index(Map<BlockShape, List<BlockEntry>> index, BlockEntry entry) {
        index.get(entry.shape()).add(entry);
        // Axis-aware rock such as basalt can serve as a full cube or an oriented pillar.
        if (entry.shape() == BlockShape.BLOCK && entry.feel() == TextureFeel.STONE && entry.block() instanceof RotatedPillarBlock) {
            index.get(BlockShape.PILLAR).add(entry);
        }
    }

    /**
     * Extracts a normalized material family key so BLOCK + STAIRS + SLAB + WALL + FENCE
     * belonging to the same material series (vanilla or modded) are grouped together.
     * Examples:
     *   minecraft:deepslate_brick_stairs -> minecraft:deepslate_brick
     *   minecraft:deepslate_bricks       -> minecraft:deepslate_brick
     *   minecraft:spruce_planks          -> minecraft:spruce
     *   minecraft:spruce_stairs          -> minecraft:spruce
     */
    public static String extractMaterialFamily(ResourceLocation id) {
        String p = id.getPath().toLowerCase(Locale.ROOT);
        String[] suffixes = {
                "_stairs", "_slab", "_wall", "_fence_gate", "_fence",
                "_trapdoor", "_door", "_planks", "_log", "_wood",
                "_stem", "_hyphae", "_carpet", "_wool", "_glass_pane",
                "_glass", "_tiles", "_tile", "_bricks", "_brick"
        };
        for (String suf : suffixes) {
            if (p.endsWith(suf) && p.length() > suf.length()) {
                if ("_bricks".equals(suf) || "_brick".equals(suf)) {
                    p = p.substring(0, p.length() - suf.length()) + "_brick";
                } else if ("_tiles".equals(suf) || "_tile".equals(suf)) {
                    p = p.substring(0, p.length() - suf.length()) + "_tile";
                } else {
                    p = p.substring(0, p.length() - suf.length());
                }
                break;
            }
        }
        if (p.startsWith("stripped_")) {
            p = p.substring("stripped_".length());
        }
        return id.getNamespace() + ":" + p;
    }

    public static boolean isTopFaceFocusedTag(String partTag) {
        if (partTag == null) return false;
        String t = partTag.toLowerCase(Locale.ROOT);
        return t.contains("roof") || t.contains("floor") || t.contains("path")
                || t.contains("terrace") || t.contains("ground") || t.contains("plaza")
                || t.contains("deck") || t.contains("bridge") || t.contains("stair")
                || t.contains("grass") || t.contains("courtyard");
    }

    /**
     * Coherent material-family matcher (Sections 3 & 4 of Master Architect Spec):
     * For a single partTag used across multiple shapes (e.g., roof_main with BLOCK + STAIRS + SLAB),
     * prefers a single compatible material family using linear-RGB top/side surface colors!
     */
    public static TagMaterialSelection matchCoherentFamilyForTag(
            String partTag,
            Set<BlockShape> shapes,
            String hexColor,
            TextureFeel preferredFeel,
            Scope scope,
            @Nullable Player player,
            boolean variation
    ) {
        return matchCoherentFamilyForTag(partTag, shapes, hexColor, preferredFeel, scope, variation, Set.of());
    }

    public static TagMaterialSelection matchCoherentFamilyForTag(
            String partTag, Set<BlockShape> shapes, String hexColor, TextureFeel preferredFeel,
            Scope scope, boolean variation, Set<Block> acquiredBlocks
    ) {
        ensureInitialized();
        boolean preferTopFace = isTopFaceFocusedTag(partTag);
        int[] targetRgb = parseHexRgb(hexColor);
        int topK = variation ? 3 : 1;

        // Gather family candidates across all series-capable shapes used by this tag
        Set<BlockShape> familyShapes = new HashSet<>();
        for (BlockShape s : shapes) {
            if (usageShape(partTag, s, preferredFeel) != s) continue;
            if (s == BlockShape.BLOCK || s == BlockShape.STAIRS || s == BlockShape.SLAB
                    || s == BlockShape.WALL || s == BlockShape.FENCE || s == BlockShape.TRAPDOOR
                    || s == BlockShape.DOOR || s == BlockShape.PILLAR) {
                familyShapes.add(s);
            }
        }

        String bestFamily = null;
        if (familyShapes.size() >= 2) {
            Map<String, Map<BlockShape, BlockEntry>> families = new java.util.HashMap<>();
            for (BlockShape s : familyShapes) {
                for (BlockEntry e : coherentMaterialPool(s, scope, preferredFeel, acquiredBlocks)) {
                    families.computeIfAbsent(e.familyKey(), k -> new EnumMap<>(BlockShape.class))
                            .putIfAbsent(s, e);
                }
            }

            double bestScore = Double.POSITIVE_INFINITY;
            for (Map.Entry<String, Map<BlockShape, BlockEntry>> fe : families.entrySet()) {
                Map<BlockShape, BlockEntry> covered = fe.getValue();
                if (covered.size() < 2) continue;
                int missing = familyShapes.size() - covered.size();
                double avgDist = 0.0;
                for (BlockEntry entry : covered.values()) {
                    avgDist += entryScore(entry, targetRgb, preferredFeel, preferTopFace);
                }
                avgDist /= covered.size();
                // Reward full family coverage heavily so stairs + slabs + blocks stay visually unified
                double totalScore = avgDist + missing * 18000.0;
                if (totalScore < bestScore) {
                    bestScore = totalScore;
                    bestFamily = fe.getKey();
                }
            }
        }

        Map<BlockShape, List<Block>> resolved = new EnumMap<>(BlockShape.class);
        boolean anyApprox = false;
        Set<BlockShape> scopeFallbacks = new HashSet<>();
        StringBuilder notes = new StringBuilder("scope=").append(scope).append("; ");
        if (bestFamily != null) {
            notes.append("family=").append(bestFamily);
        } else {
            notes.append("per_shape_match");
        }

        for (BlockShape shape : shapes) {
            BlockShape use = usageShape(partTag, shape, preferredFeel);
            List<Block> chosen = matchBlocksByShapeInternal(
                    use, hexColor, preferredFeel, scope, acquiredBlocks, topK, preferTopFace, bestFamily, true);
            if (chosen.isEmpty()) {
                scopeFallbacks.add(shape);
                chosen = matchBlocksByShapeInternal(use, hexColor, preferredFeel, Scope.ALL_VANILLA,
                        Set.of(), topK, preferTopFace, null, true);
                notes.append("; ").append(scope).append(" has no ").append(shape).append(" candidate, used ALL_VANILLA");
            }
            resolved.put(shape, chosen);
            if (!chosen.isEmpty() && preferredFeel != TextureFeel.ANY) {
                Block primary = chosen.get(0);
                ResourceLocation id = BuiltInRegistries.BLOCK.getKey(primary);
                TextureFeel actual = detectTextureFeel(primary, primary.defaultBlockState(), id);
                if (actual != preferredFeel) notes.append("; ").append(shape).append(" uses ").append(actual)
                        .append(" for requested ").append(preferredFeel);
                if (shape == BlockShape.PILLAR && !primary.defaultBlockState().hasProperty(RotatedPillarBlock.AXIS)) {
                    notes.append("; PILLAR uses a solid cube with no axis property");
                }
            }
            if (!chosen.isEmpty()) {
                BlockSurfaceColorIndex.SurfaceColor sc = BlockSurfaceColorIndex.getSurfaceColor(chosen.get(0));
                if (sc.approximate()) anyApprox = true;
            }
        }

        return new TagMaterialSelection(partTag, bestFamily != null ? bestFamily : "mixed", resolved, anyApprox,
                Set.copyOf(scopeFallbacks), notes.toString());
    }

    // The catalog is for discovery. A natural resource can be searchable and pinnable
    // without competing against brick or stone in a facade color match.
    private static boolean isResource(BlockEntry e) {
        String id = e.id().getPath();
        if (id.startsWith("raw_") || id.endsWith("_ore") || id.startsWith("ore_")
                || id.contains("_ore_") || id.equals("ancient_debris")) return true;
        return e.block().defaultBlockState().getTags().anyMatch(tag -> {
            String key = tag.location().getPath();
            return key.equals("ores") || key.startsWith("ores/") || key.startsWith("storage_blocks/raw_");
        });
    }

    private static boolean luminous(BlockEntry e) {
        return e.block().defaultBlockState().getLightEmission() > 0;
    }

    private static synchronized List<BlockEntry> automaticPool(BlockShape shape, Scope scope, Set<Block> acquired) {
        List<BlockEntry> candidates = materialPool(shape, scope, acquired);
        if (shape == BlockShape.BLOCK || shape == BlockShape.PILLAR) {
            candidates.removeIf(e -> resources.contains(e.block()) || luminous(e));
        }
        return candidates;
    }

    private static BlockShape usageShape(String tag, BlockShape shape, TextureFeel feel) {
        if (shape != BlockShape.BLOCK) return shape;
        if (feel == TextureFeel.GLASS) return BlockShape.GLASS;
        String name = tag.toLowerCase(Locale.ROOT);
        if (name.matches("(?:.*[_.:-])?(light|lights|lighting|lamp|lamps|glow|lantern|illumination)(?:[_.:-]\\d+)?")
                || name.equals("照明") || name.equals("灯光")) return BlockShape.GLOW;
        return shape;
    }

    private static boolean isExcludedBlock(Block block, ResourceLocation id) {
        // Reject all machines, containers, workstations, spawners, etc. (EntityBlock)
        if (block instanceof EntityBlock) {
            return true;
        }
        String p = id.getPath();
        if (p.equals("air") || p.endsWith("_air") || p.contains("command") || p.contains("structure") || p.contains("jigsaw")
                || p.contains("barrier") || p.contains("spawner") || p.contains("tnt")
                || p.equals("bed") || p.endsWith("_bed")
                || p.contains("shulker") || p.contains("infested")
                || p.endsWith("_ore") || p.contains("_ore_")
                || p.contains("piston")
                || p.contains("hopper") || p.contains("chest") || p.contains("furnace") || p.contains("button")
                || p.contains("pressure_plate") || p.contains("sign") || p.contains("banner") || p.contains("coral")
                || p.equals("ice") || p.endsWith("_ice")
                || (p.contains("sand") && !p.contains("sandstone")) || p.contains("gravel")
                || p.contains("powder") || p.contains("anvil") || p.contains("sculk") || p.contains("portal")
                || p.contains("fire") || p.contains("water") || p.contains("lava") || p.contains("cake")
                || p.equals("rail") || p.endsWith("_rail")
                || p.contains("candle") || p.endsWith("_head") || p.endsWith("_wall_head") || p.contains("skull")
                || p.contains("sapling") || p.contains("waxed_") || p.contains("glazed_terracotta")
                || p.contains("farmland") || p.contains("dirt_path") || p.contains("sponge")
                || p.contains("dropper") || p.contains("dispenser") || p.contains("observer")
                || p.contains("repeater") || p.contains("comparator") || p.contains("redstone")
                || p.contains("blueprint_cannon")
                // Exclude non-architectural workstations, utility blocks, crops, organic & raw blocks
                || p.contains("crafter") || p.contains("smoker") || p.contains("stonecutter")
                || p.contains("grindstone") || p.contains("lodestone") || p.contains("smithing")
                || p.contains("cartography") || p.contains("fletching") || p.contains("crafting_table")
                || p.contains("loom") || p.contains("composter") || p.contains("cauldron")
                || p.contains("note_block") || p.contains("jukebox") || p.contains("target")
                || p.contains("barrel") || p.contains("beehive") || p.contains("bee_nest")
                || p.contains("lectern") || p.contains("bookshelf") || p.contains("respawn_anchor")
                || p.contains("enchanting") || p.contains("brewing") || p.contains("beacon")
                || p.contains("vault") || p.contains("trial") || p.contains("sniffer")
                || p.contains("pumpkin") || p.contains("melon") || p.contains("hay_block")
                || p.contains("bone_block") || p.contains("slime") || p.contains("honey")
                || p.contains("mycelium") || p.contains("podzol") || p.contains("grass_block")
                || p.equals("dirt") || p.contains("coarse_dirt") || p.contains("rooted_dirt")
                || p.equals("mud") || p.equals("clay") || p.contains("snow_block")
                || p.contains("magma") || p.contains("soul_sand") || p.contains("soul_soil")
                || p.contains("netherrack") || p.contains("end_stone") || p.contains("glowstone")
                || p.contains("shroomlight") || p.contains("froglight") || p.contains("mushroom")
                || p.contains("wart") || p.contains("kelp") || p.contains("moss_block")
                || p.contains("dripstone") || p.contains("amethyst") || p.contains("obsidian")
                || p.contains("bedrock") || p.contains("reinforced_deepslate") || p.contains("ancient_debris")
                || p.contains("raw_") || p.contains("coal_block") || p.contains("diamond_block")
                || p.contains("emerald_block") || p.contains("lapis_block") || p.contains("netherite_block")) {
            return true;
        }
        return !block.defaultBlockState().getFluidState().isEmpty();
    }

    @Nullable
    static boolean isGlassPane(Block block, ResourceLocation id) {
        return block instanceof IronBarsBlock && id.getPath().contains("glass_pane");
    }

    private static BlockShape detectShape(Block block, BlockState state, ResourceLocation id) {
        String p = id.getPath();
        if (block instanceof StairBlock) return BlockShape.STAIRS;
        if (block instanceof SlabBlock) return BlockShape.SLAB;
        if (block instanceof WallBlock) return BlockShape.WALL;
        if (block instanceof FenceBlock) return BlockShape.FENCE;
        if (block instanceof TrapDoorBlock) return BlockShape.TRAPDOOR;
        if (block instanceof DoorBlock) return BlockShape.DOOR;
        if (block instanceof LanternBlock) return BlockShape.LANTERN;
        if (block instanceof ChainBlock) return BlockShape.CHAIN;
        if (block instanceof FlowerPotBlock) return BlockShape.FLOWER_POT;
        if (block instanceof CarpetBlock) return BlockShape.CARPET;
        if (block instanceof LeavesBlock || state.is(BlockTags.LEAVES)) return BlockShape.LEAVES;
        if (isGlassPane(block, id)) return BlockShape.GLASS_PANE;
        if (block instanceof TransparentBlock || (p.contains("glass") && !p.contains("pane"))) return BlockShape.GLASS;
        if (state.is(BlockTags.LOGS) || (block instanceof RotatedPillarBlock && (p.contains("log") || p.contains("pillar") || p.contains("wood") || p.contains("stem")))) {
            return BlockShape.PILLAR;
        }
        // Only accept true full solid 1x1x1 cubes for BlockShape.BLOCK
        if (state.canOcclude() && Block.isShapeFullBlock(state.getCollisionShape(EmptyBlockGetter.INSTANCE, BlockPos.ZERO))) {
            return BlockShape.BLOCK;
        }
        return null;
    }

    private static TextureFeel detectTextureFeel(Block block, BlockState state, ResourceLocation id) {
        String p = id.getPath();
        if (block instanceof LeavesBlock || state.is(BlockTags.LEAVES)) return TextureFeel.LEAVES;
        if (p.contains("glass")) return TextureFeel.GLASS;
        if (p.contains("wool") || p.contains("carpet")) return TextureFeel.WOOL;
        if (p.contains("iron") || p.contains("copper") || p.contains("gold") || p.contains("brass") || p.contains("steel") || p.contains("metal")) return TextureFeel.METAL;
        if (state.is(BlockTags.PLANKS) || state.is(BlockTags.LOGS) || state.is(BlockTags.WOODEN_STAIRS)
                || state.is(BlockTags.WOODEN_SLABS) || state.is(BlockTags.WOODEN_FENCES)
                || state.is(BlockTags.WOODEN_TRAPDOORS) || state.is(BlockTags.WOODEN_DOORS)
                || p.contains("oak") || p.contains("spruce") || p.contains("birch") || p.contains("jungle")
                || p.contains("acacia") || p.contains("mangrove") || p.contains("cherry") || p.contains("bamboo")
                || p.contains("crimson") || p.contains("warped") || p.contains("wood") || p.contains("plank") || p.contains("timber")) {
            return TextureFeel.WOOD;
        }
        if (p.contains("terracotta") || p.contains("concrete") || p.contains("calcite") || p.contains("quartz")
                || p.contains("plaster") || p.contains("stucco") || p.contains("sandstone") || p.contains("mud_brick")) {
            return TextureFeel.PLASTER;
        }
        if (p.contains("stone") || p.contains("brick") || p.contains("cobble") || p.contains("deepslate")
                || p.contains("andesite") || p.contains("diorite") || p.contains("granite") || p.contains("tuff")
                || p.contains("basalt") || p.contains("prismarine") || p.contains("slate") || p.contains("blackstone")) {
            return TextureFeel.STONE;
        }
        return TextureFeel.ANY;
    }

    /**
     * Matches the closest blocks strictly of the requested BlockShape, preferring matching TextureFeel and RGB.
     */
    public static List<Block> matchBlocksByShape(
            BlockShape shape,
            String hexColor,
            TextureFeel preferredFeel,
            Scope scope,
            @Nullable Player player,
            int topK
    ) {
        var blocks = matchBlocksByShapeInternal(shape, hexColor, preferredFeel, scope, Set.of(), topK, false, null, false);
        return blocks.isEmpty()
                ? matchBlocksByShapeInternal(shape, hexColor, preferredFeel, Scope.ALL_VANILLA, Set.of(), topK, false, null, false)
                : blocks;
    }

    private static List<Block> matchBlocksByShapeInternal(
            BlockShape shape,
            String hexColor,
            TextureFeel preferredFeel,
            Scope scope,
            Set<Block> acquiredBlocks,
            int topK,
            boolean preferTopFace,
            @Nullable String preferredFamily,
            boolean coherentMaterial
    ) {
        ensureInitialized();

        if (shape == BlockShape.BLOCK && preferredFeel == TextureFeel.GLASS) shape = BlockShape.GLASS;
        if (shape == BlockShape.WATER) return List.of(Blocks.WATER);
        List<Block> special = specialCandidates(shape, hexColor);
        boolean limitedScope = scope == Scope.NATURAL || scope == Scope.ACQUIRED;
        if (!special.isEmpty() && !limitedScope) {
            return switch (shape) {
                case LANTERN -> List.of(special.get(0));
                case GLOW -> special.get(0) == Blocks.SEA_LANTERN ? List.of(special.get(0)) : special.subList(0, 2);
                default -> special;
            };
        }

        int[] rgb = parseHexRgb(hexColor);
        List<BlockEntry> pool = coherentMaterial ? coherentMaterialPool(shape, scope, preferredFeel, acquiredBlocks)
                : automaticPool(shape, scope, acquiredBlocks);
        if (limitedScope && !special.isEmpty()) {
            List<Block> allowed = special.stream().filter(block -> isInScope(block, scope, acquiredBlocks)).toList();
            if (!allowed.isEmpty()) return allowed;
        }
        if (pool.isEmpty() && shape == BlockShape.PILLAR) pool = automaticPool(BlockShape.BLOCK, scope, acquiredBlocks);
        if (pool.isEmpty() && scope == Scope.SURVIVAL) pool = automaticPool(shape, Scope.ALL_VANILLA, Set.of());
        if (pool.isEmpty()) return limitedScope ? List.of() : List.of(defaultFallback(shape));

        // Sort by sampled surface linear-RGB distance + texture feel + coherent family preference
        pool.sort(Comparator.comparingDouble(e -> {
            double dist = entryScore(e, rgb, preferredFeel, preferTopFace);
            if (preferredFamily != null && preferredFamily.equals(e.familyKey())) {
                dist -= 60000.0; // strict coherent family preference so stairs/slabs/blocks stay unified
            }
            return dist;
        }));

        List<Block> results = new ArrayList<>();
        for (int i = 0; i < Math.min(topK, pool.size()); i++) {
            results.add(pool.get(i).block());
        }
        return results;
    }

    private static List<BlockEntry> coherentMaterialPool(
            BlockShape shape, Scope scope, TextureFeel preferredFeel, Set<Block> acquiredBlocks
    ) {
        List<BlockEntry> pool = automaticPool(shape, scope, acquiredBlocks);
        if (preferredFeel == TextureFeel.ANY) return pool;

        List<BlockEntry> matching = new ArrayList<>();
        for (BlockEntry entry : pool) {
            if (entry.feel() == preferredFeel) matching.add(entry);
        }
        if (matching.isEmpty() && shape == BlockShape.PILLAR && preferredFeel == TextureFeel.STONE) {
            // Prefer a solid stone column built from cubes to a wooden log if the scope has no stone pillar.
            List<BlockEntry> cubes = automaticPool(BlockShape.BLOCK, scope, acquiredBlocks);
            for (BlockEntry cube : cubes) {
                if (cube.feel() == preferredFeel) matching.add(cube);
            }
        }
        return matching.isEmpty() ? pool : matching;
    }

    private static double entryScore(BlockEntry e, int[] targetRgb, TextureFeel preferredFeel, boolean preferTopFace) {
        BlockSurfaceColorIndex.SurfaceColor sc = BlockSurfaceColorIndex.getSurfaceColor(e.block());
        int er = preferTopFace ? sc.topR() : sc.sideR();
        int eg = preferTopFace ? sc.topG() : sc.sideG();
        int eb = preferTopFace ? sc.topB() : sc.sideB();
        double dist = colorDistanceSq(targetRgb[0], targetRgb[1], targetRgb[2], er, eg, eb);
        if (preferredFeel != TextureFeel.ANY && e.feel() != preferredFeel) {
            dist += 22000.0; // strong penalty for wrong material texture feel
        }
        return dist;
    }

    /**
     * Applies full BlockState properties (facing, half/top, slab type, pillar axis, trapdoor open, lantern hanging, door half).
     */
    public static BlockState resolveVoxelState(
            List<Block> candidates,
            boolean variation,
            int x, int y, int z,
            VoxelScriptEngine.TaggedVoxel tv
    ) {
        if (candidates.isEmpty()) {
            return Blocks.STONE.defaultBlockState();
        }
        int idx = 0;
        if ((variation || tv.shape() == BlockShape.FLOWER_POT) && candidates.size() > 1) {
            int hash = Math.abs((x * 73856093) ^ (y * 19349663) ^ (z * 83492791));
            if (tv.shape() == BlockShape.FLOWER_POT) {
                idx = hash % candidates.size();
            } else {
                int roll = hash % 10;
                if (roll >= 9 && candidates.size() >= 3) idx = 2;
                else if (roll >= 6) idx = 1;
            }
        }

        BlockState state = candidates.get(idx).defaultBlockState();

        if (state.hasProperty(BlockStateProperties.BED_PART)) {
            state = state.setValue(BlockStateProperties.BED_PART, tv.topHalf()
                    ? net.minecraft.world.level.block.state.properties.BedPart.HEAD
                    : net.minecraft.world.level.block.state.properties.BedPart.FOOT);
        }
        if (tv.axis() != null && state.hasProperty(RotatedPillarBlock.AXIS)) {
            state = state.setValue(RotatedPillarBlock.AXIS, tv.axis());
        }
        if (tv.facing() != null && tv.facing().getAxis().isHorizontal()) {
            if (state.hasProperty(StairBlock.FACING)) {
                state = state.setValue(StairBlock.FACING, tv.facing());
            } else if (state.hasProperty(TrapDoorBlock.FACING)) {
                state = state.setValue(TrapDoorBlock.FACING, tv.facing());
            } else if (state.hasProperty(DoorBlock.FACING)) {
                state = state.setValue(DoorBlock.FACING, tv.facing());
            } else if (state.hasProperty(BlockStateProperties.HORIZONTAL_FACING)) {
                state = state.setValue(BlockStateProperties.HORIZONTAL_FACING, tv.facing());
            } else if (state.hasProperty(BlockStateProperties.FACING)) {
                state = state.setValue(BlockStateProperties.FACING, tv.facing());
            }
        }
        if (state.hasProperty(StairBlock.HALF)) {
            state = state.setValue(StairBlock.HALF, tv.topHalf() ? Half.TOP : Half.BOTTOM);
        }
        if (state.hasProperty(SlabBlock.TYPE)) {
            state = state.setValue(SlabBlock.TYPE, tv.topHalf() ? SlabType.TOP : SlabType.BOTTOM);
        }
        if (state.hasProperty(TrapDoorBlock.HALF)) {
            state = state.setValue(TrapDoorBlock.HALF, tv.topHalf() ? Half.TOP : Half.BOTTOM);
        }
        if (state.hasProperty(TrapDoorBlock.OPEN)) {
            state = state.setValue(TrapDoorBlock.OPEN, tv.openOrHanging());
        }
        if (state.hasProperty(DoorBlock.HALF)) {
            state = state.setValue(DoorBlock.HALF, tv.topHalf() ? DoubleBlockHalf.UPPER : DoubleBlockHalf.LOWER);
        }
        if (state.hasProperty(LanternBlock.HANGING)) {
            state = state.setValue(LanternBlock.HANGING, tv.openOrHanging());
        }
        return state;
    }

    public static boolean hasCandidates(BlockShape shape, Scope scope, Set<Block> acquiredBlocks) {
        ensureInitialized();
        if (shape == BlockShape.WATER) return true;
        return specialCandidates(shape, "#808080").stream().anyMatch(block -> isInScope(block, scope, acquiredBlocks))
                || !materialPool(shape, scope, acquiredBlocks).isEmpty()
                || (shape == BlockShape.PILLAR && !materialPool(BlockShape.BLOCK, scope, acquiredBlocks).isEmpty());
    }

    private static List<Block> specialCandidates(BlockShape shape, String hexColor) {
        return switch (shape) {
            case TORCH -> List.of(Blocks.TORCH);
            case CHAIN -> List.of(Blocks.CHAIN);
            case GLOW -> {
                int[] rgb = parseHexRgb(hexColor);
                if (rgb[2] > rgb[0] + 20) yield List.of(Blocks.SEA_LANTERN, Blocks.SHROOMLIGHT, Blocks.GLOWSTONE, Blocks.OCHRE_FROGLIGHT);
                if (rgb[0] > rgb[2] + 40) yield List.of(Blocks.SHROOMLIGHT, Blocks.GLOWSTONE, Blocks.OCHRE_FROGLIGHT, Blocks.SEA_LANTERN);
                yield List.of(Blocks.OCHRE_FROGLIGHT, Blocks.SHROOMLIGHT, Blocks.GLOWSTONE, Blocks.SEA_LANTERN);
            }
            case FLOWER_POT -> List.of(Blocks.POTTED_POPPY, Blocks.POTTED_FERN, Blocks.POTTED_BLUE_ORCHID, Blocks.POTTED_DANDELION);
            case LANTERN -> {
                int[] rgb = parseHexRgb(hexColor);
                yield rgb[2] > rgb[0] + 35 ? List.of(Blocks.SOUL_LANTERN, Blocks.LANTERN) : List.of(Blocks.LANTERN, Blocks.SOUL_LANTERN);
            }
            default -> List.of();
        };
    }

    /** Exact pins also accept full glass cubes for set/box, never glass panes. */
    public static synchronized List<Block> buildingMaterials(BlockShape shape, Scope scope, Set<Block> acquiredBlocks) {
        return compatibleEntries(shape, scope, acquiredBlocks).stream().filter(ModpackBlockMatcher::canPin)
                .map(BlockEntry::block).toList();
    }

    static synchronized List<BlockEntry> compatibleEntries(BlockShape shape, Scope scope, Set<Block> acquiredBlocks) {
        var entries = materialPool(shape, scope, acquiredBlocks);
        if (shape == BlockShape.BLOCK) {
            for (var entry : materialPool(BlockShape.GLASS, scope, acquiredBlocks)) {
                if (glassCubes.contains(entry.block())) entries.add(entry);
            }
        }
        return entries;
    }

    static boolean canPin(BlockEntry entry) {
        Block b = entry.block();
        return b.asItem() instanceof BlockItem item && item.getBlock() == b
                && !b.defaultBlockState().hasBlockEntity() && b.defaultDestroyTime() >= 0
                && !b.defaultBlockState().isAir() && !(b instanceof net.minecraft.world.level.block.TntBlock);
    }

    static synchronized List<BlockEntry> catalogEntries(BlockShape shape) {
        ensureInitialized();
        return List.copyOf(EXTENDED_BY_SHAPE.get(shape));
    }

    static synchronized List<BlockEntry> materialPool(BlockShape shape, Scope scope, Set<Block> acquiredBlocks) {
        ensureInitialized();
        var entries = new ArrayList<BlockEntry>();
        if (scope == Scope.NATURAL || scope == Scope.ACQUIRED) {
            for (BlockEntry entry : EXTENDED_BY_SHAPE.get(shape)) {
                if (isInScope(entry.block(), scope, acquiredBlocks)) entries.add(entry);
            }
        } else {
            for (BlockEntry entry : BY_SHAPE.get(shape)) {
                if (scope != Scope.ALL_MODPACK && !entry.isVanilla()) continue;
                if (scope == Scope.SURVIVAL && !isSurvivalCommonBlock(entry.id().getPath())) continue;
                entries.add(entry);
            }
            if (scope != Scope.SURVIVAL) {
                Set<Block> alreadyIncluded = new HashSet<>();
                for (BlockEntry entry : entries) alreadyIncluded.add(entry.block());
                for (BlockEntry entry : EXTENDED_BY_SHAPE.get(shape)) {
                    if ((entry.isVanilla() || scope == Scope.ALL_MODPACK) && isNaturalBlock(entry.block())
                            && alreadyIncluded.add(entry.block())) {
                        entries.add(entry);
                    }
                }
            }
        }
        return entries;
    }

    private static boolean isInScope(Block block, Scope scope, Set<Block> acquiredBlocks) {
        return switch (scope) {
            case NATURAL -> isNaturalBlock(block);
            case ACQUIRED -> acquiredBlocks.contains(block);
            default -> "minecraft".equals(BuiltInRegistries.BLOCK.getKey(block).getNamespace()) || scope == Scope.ALL_MODPACK;
        };
    }

    /**
     * Filters out rare / Nether / End / Ocean Monument / expensive blocks for Survival Common Materials mode,
     * keeping easy-to-obtain Overworld woods, stones, bricks, terracotta, concrete, wool, glass, and lighting.
     */
    private static boolean isSurvivalCommonBlock(String p) {
        if (p.contains("quartz") || p.contains("prismarine") || p.contains("purpur")
                || p.contains("end_stone") || p.contains("blackstone") || p.contains("basalt")
                || p.contains("nether_brick") || p.contains("crimson") || p.contains("warped")
                || p.contains("copper") || p.contains("calcite") || p.contains("sea_lantern")
                || p.contains("soul_") || p.contains("iron_door") || p.contains("iron_trapdoor")
                || p.contains("gold_") || p.contains("iron_block") || p.contains("oxidized")
                || p.contains("weathered") || p.contains("exposed_") || p.contains("waxed_")
                || p.contains("tinted_glass") || p.contains("mangrove") || p.contains("red_sandstone")
                || p.contains("deepslate_tile")) {
            return false;
        }
        return true;
    }

    private static Block defaultFallback(BlockShape shape) {
        return switch (shape) {
            case AIR -> Blocks.AIR;
            case BLOCK -> Blocks.STONE_BRICKS;
            case PILLAR -> Blocks.SPRUCE_LOG;
            case STAIRS -> Blocks.SPRUCE_STAIRS;
            case SLAB -> Blocks.SPRUCE_SLAB;
            case WALL -> Blocks.COBBLESTONE_WALL;
            case FENCE -> Blocks.OAK_FENCE;
            case TRAPDOOR -> Blocks.SPRUCE_TRAPDOOR;
            case DOOR -> Blocks.OAK_DOOR;
            case GLASS -> Blocks.GLASS;
            case GLASS_PANE -> Blocks.GLASS_PANE;
            case LANTERN -> Blocks.LANTERN;
            case TORCH -> Blocks.TORCH;
            case FLOWER_POT -> Blocks.POTTED_POPPY;
            case LEAVES -> Blocks.OAK_LEAVES;
            case CHAIN -> Blocks.CHAIN;
            case CARPET -> Blocks.WHITE_CARPET;
            case DECOR -> Blocks.BARREL;
            case WATER -> Blocks.WATER;
            case GLOW -> Blocks.SHROOMLIGHT;
        };
    }

    // Explicit furniture is separate from auto-paint candidates. Never expose arbitrary block entities.
    static final Map<String, Block> FURNITURE = furniture();

    private static Map<String, Block> furniture() {
        Map<String, Block> result = new java.util.TreeMap<>();
        for (Block block : List.of(Blocks.CAMPFIRE, Blocks.SOUL_CAMPFIRE, Blocks.STONECUTTER, Blocks.COMPOSTER,
                Blocks.BARREL, Blocks.CHEST, Blocks.CRAFTING_TABLE, Blocks.FURNACE, Blocks.SMOKER, Blocks.BLAST_FURNACE,
                Blocks.BOOKSHELF, Blocks.ANVIL, Blocks.GRINDSTONE, Blocks.SMITHING_TABLE, Blocks.LOOM,
                Blocks.CARTOGRAPHY_TABLE, Blocks.LECTERN, Blocks.CAULDRON, Blocks.BREWING_STAND, Blocks.HAY_BLOCK,
                Blocks.JUKEBOX, Blocks.ENCHANTING_TABLE, Blocks.BELL, Blocks.SCAFFOLDING, Blocks.ENDER_CHEST,
                Blocks.FLETCHING_TABLE, Blocks.NOTE_BLOCK, Blocks.LODESTONE, Blocks.FLOWER_POT,
                Blocks.CHISELED_BOOKSHELF)) {
            result.put(BuiltInRegistries.BLOCK.getKey(block).getPath(), block);
        }
        for (var color : net.minecraft.world.item.DyeColor.values()) {
            String name = color.getName() + "_bed";
            result.put(name, BuiltInRegistries.BLOCK.get(ResourceLocation.parse("minecraft:" + name)));
        }
        return java.util.Collections.unmodifiableMap(result);
    }

    public static String decorName(String raw) {
        String kind = raw.trim().toLowerCase(Locale.ROOT).replaceFirst("^decor:", "").replaceFirst("^minecraft:", "");
        return switch (kind) {
            case "workbench", "crafting table" -> "crafting_table";
            case "fire" -> "campfire";
            case "bed" -> "red_bed";
            case "hay", "hay_bale" -> "hay_block";
            default -> kind;
        };
    }

    public static boolean isKnownDecorKind(String name) {
        return name != null && FURNITURE.containsKey(decorName(name));
    }

    public static Set<String> knownDecorAliases() {
        Set<String> aliases = new java.util.LinkedHashSet<>(FURNITURE.keySet());
        aliases.add("bed");
        aliases.add("workbench");
        aliases.add("fire");
        aliases.add("hay");
        aliases.add("hay_bale");
        return java.util.Collections.unmodifiableSet(aliases);
    }

    public static Block resolveDecorBlock(String partTag) {
        Block block = FURNITURE.get(decorName(partTag));
        if (block == null) throw new IllegalArgumentException("Unsupported decor " + partTag
                + ". Query find_materials shape DECOR. Painting entities are unsupported; use a block mosaic instead.");
        return block;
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

    private static double colorDistanceSq(int r1, int g1, int b1, int r2, int g2, int b2) {
        double dr = r1 - r2;
        double dg = g1 - g2;
        double db = b1 - b2;
        return 2.0 * dr * dr + 4.0 * dg * dg + 3.0 * db * db;
    }
}
