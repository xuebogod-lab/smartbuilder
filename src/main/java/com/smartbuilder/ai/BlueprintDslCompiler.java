package com.smartbuilder.ai;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.smartbuilder.ai.VoxelScriptEngine.BlockShape;
import com.smartbuilder.data.BlockStateUtil;
import com.smartbuilder.data.BlueprintData;
import com.smartbuilder.data.SelectionBox;
import net.minecraft.core.BlockPos;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

public final class BlueprintDslCompiler {

    private BlueprintDslCompiler() {}

    public record PaletteEntry(
            String hexColor,
            ModpackBlockMatcher.TextureFeel feel,
            boolean variation,
            @Nullable ModpackBlockMatcher.Scope scope
    ) {
        public PaletteEntry(String hexColor, ModpackBlockMatcher.TextureFeel feel, boolean variation) {
            this(hexColor, feel, variation, null);
        }
    }

    public record DemoBundle(
            String title,
            String summary,
            VoxelScriptEngine.ScriptResult shapeResult,
            Map<String, PaletteEntry> defaultPalette
    ) {}

    /**
     * Robustly extracts the first balanced JSON object from raw AI output,
     * properly respecting string literals and escape sequences so stray trailing '}'
     * or extra commentary after the JSON never breaks Gson parsing.
     */
    public static String extractJsonObject(String raw) {
        if (raw == null) {
            throw new IllegalArgumentException("Empty AI response");
        }
        String trimmed = raw.trim();
        int start = trimmed.indexOf('{');
        if (start < 0) {
            throw new IllegalArgumentException("No JSON object found in AI response");
        }

        int depth = 0;
        boolean inString = false;
        boolean escaped = false;
        for (int i = start; i < trimmed.length(); i++) {
            char c = trimmed.charAt(i);
            if (inString) {
                if (escaped) {
                    escaped = false;
                } else if (c == '\\') {
                    escaped = true;
                } else if (c == '"') {
                    inString = false;
                }
            } else {
                if (c == '"') {
                    inString = true;
                } else if (c == '{') {
                    depth++;
                } else if (c == '}') {
                    depth--;
                    if (depth == 0) {
                        return trimmed.substring(start, i + 1);
                    }
                }
            }
        }

        // Fallback if truncated without balanced closing brace
        int lastBrace = trimmed.lastIndexOf('}');
        if (lastBrace > start) {
            return trimmed.substring(start, lastBrace + 1);
        }
        throw new IllegalArgumentException("Unterminated JSON object in AI response");
    }

    public static Map<String, PaletteEntry> parsePaintPalette(JsonObject paletteObj) {
        Map<String, PaletteEntry> map = new LinkedHashMap<>();
        if (paletteObj == null) return map;

        for (Map.Entry<String, JsonElement> entry : paletteObj.entrySet()) {
            String tag = entry.getKey().trim().toLowerCase(Locale.ROOT);
            JsonElement val = entry.getValue();
            if (val.isJsonObject()) {
                JsonObject obj = val.getAsJsonObject();
                String color = obj.has("color") ? obj.get("color").getAsString() : "#B0B0B0";
                String mat = obj.has("material") ? obj.get("material").getAsString()
                        : (obj.has("texture") ? obj.get("texture").getAsString() : guessFeelName(tag));
                boolean variation = obj.has("variation") && obj.get("variation").getAsBoolean();
                var scope = obj.has("scope") && obj.get("scope").isJsonPrimitive()
                        ? ModpackBlockMatcher.Scope.parse(obj.get("scope").getAsString()) : null;
                map.put(tag, new PaletteEntry(color, ModpackBlockMatcher.TextureFeel.parse(mat), variation, scope));
            } else if (val.isJsonPrimitive()) {
                map.put(tag, new PaletteEntry(
                        val.getAsString(),
                        ModpackBlockMatcher.TextureFeel.parse(guessFeelName(tag)),
                        false
                ));
            }
        }
        return map;
    }

    private static String guessFeelName(String tag) {
        if (tag.contains("frame") || tag.contains("pillar") || tag.contains("wood") || tag.contains("floor")
                || tag.contains("terrace") || tag.contains("deck") || tag.contains("fence")
                || tag.contains("shutter") || tag.contains("door")) return "wood";
        if (tag.contains("foundation") || tag.contains("chimney") || tag.contains("stone")
                || tag.contains("base") || tag.contains("roof")) return "stone";
        if (tag.contains("window") || tag.contains("glass")) return "glass";
        if (tag.contains("leaf") || tag.contains("foliage") || tag.contains("bush")) return "leaves";
        if (tag.contains("carpet") || tag.contains("rug")) return "wool";
        if (tag.contains("chain") || tag.contains("metal")) return "metal";
        return "plaster";
    }

    /**
     * Stage 1 Whitebox preview renderer: renders EVERY BlockShape in its exact 3D Minecraft geometry
     * using clean neutral white/gray maquette blocks (upside-down stairs, slabs, walls, trapdoors,
     * glass panes, hanging lanterns, flower pots, chains) before Stage 2 paints them!
     */
    public static Map<BlockPos, BlockState> renderWhitebox(Map<BlockPos, VoxelScriptEngine.TaggedVoxel> voxels) {
        Map<BlockPos, BlockState> out = new HashMap<>(voxels.size());
        for (Map.Entry<BlockPos, VoxelScriptEngine.TaggedVoxel> e : voxels.entrySet()) {
            BlockPos pos = e.getKey();
            VoxelScriptEngine.TaggedVoxel tv = e.getValue();
            if (tv.shape() == BlockShape.AIR) {
                out.put(pos, Blocks.AIR.defaultBlockState());
                continue;
            }
            if (tv.shape() == BlockShape.DECOR) {
                Block decorBlock = ModpackBlockMatcher.resolveDecorBlock(tv.partTag());
                BlockState state = ModpackBlockMatcher.resolveVoxelState(
                        List.of(decorBlock), false, pos.getX(), pos.getY(), pos.getZ(), tv);
                out.put(pos, state);
                continue;
            }
            Block whiteBlock = switch (tv.shape()) {
                case AIR -> Blocks.AIR;
                case BLOCK -> (tv.partTag().contains("foundation") || tv.partTag().contains("chimney"))
                        ? Blocks.SMOOTH_STONE : Blocks.WHITE_CONCRETE;
                case PILLAR -> Blocks.QUARTZ_PILLAR;
                case STAIRS -> Blocks.QUARTZ_STAIRS;
                case SLAB -> Blocks.QUARTZ_SLAB;
                case WALL -> Blocks.DIORITE_WALL;
                case FENCE -> Blocks.BIRCH_FENCE;
                case TRAPDOOR -> Blocks.IRON_TRAPDOOR;
                case DOOR -> Blocks.IRON_DOOR;
                case GLASS -> Blocks.LIGHT_GRAY_STAINED_GLASS;
                case GLASS_PANE -> Blocks.LIGHT_GRAY_STAINED_GLASS_PANE;
                case LANTERN -> Blocks.LANTERN;
                case TORCH -> Blocks.TORCH;
                case FLOWER_POT -> Blocks.FLOWER_POT;
                case LEAVES -> Blocks.AZALEA_LEAVES;
                case CHAIN -> Blocks.CHAIN;
                case CARPET -> Blocks.WHITE_CARPET;
                case DECOR -> ModpackBlockMatcher.resolveDecorBlock(tv.partTag());
                case WATER -> Blocks.WATER;
                case GLOW -> Blocks.SEA_LANTERN;
            };
            BlockState state = ModpackBlockMatcher.resolveVoxelState(
                    List.of(whiteBlock), false, pos.getX(), pos.getY(), pos.getZ(), tv);
            out.put(pos, state);
        }
        return out;
    }

    /**
     * Stage 2 Painted renderer: maps each (partTag, BlockShape) pair to a coherent material family
     * matching the exact geometry + material texture feel + sampled surface RGB in the active scope.
     */
    public static Map<BlockPos, BlockState> renderPainted(
            Map<BlockPos, VoxelScriptEngine.TaggedVoxel> voxels,
            Map<String, PaletteEntry> palette,
            ModpackBlockMatcher.Scope scope,
            @Nullable Player player
    ) {
        return renderPaintedWithProvenance(voxels, palette, scope, player).blocks();
    }

    public record CompiledPaintResult(
            Map<BlockPos, BlockState> blocks,
            Map<String, ModpackBlockMatcher.TagMaterialSelection> selections,
            List<String> adjacencyWarnings
    ) {}

    public static CompiledPaintResult renderPaintedWithProvenance(
            Map<BlockPos, VoxelScriptEngine.TaggedVoxel> voxels,
            Map<String, PaletteEntry> palette,
            ModpackBlockMatcher.Scope scope,
            @Nullable Player player
    ) {
        return renderClassifiedPalette(voxels, palette, scope, Set.of());
    }

    public static CompiledPaintResult renderClassifiedPalette(
            Map<BlockPos, VoxelScriptEngine.TaggedVoxel> voxels,
            Map<String, PaletteEntry> palette,
            ModpackBlockMatcher.Scope defaultScope,
            Set<Block> acquiredBlocks
    ) {
        // 1. Collect all shapes used per partTag so multi-shape parts pick a coherent family
        Map<String, java.util.Set<BlockShape>> shapesByTag = new HashMap<>();
        for (VoxelScriptEngine.TaggedVoxel tv : voxels.values()) {
            if (tv.shape() == BlockShape.AIR || tv.shape() == BlockShape.DECOR) continue;
            shapesByTag.computeIfAbsent(tv.partTag(), k -> new java.util.LinkedHashSet<>()).add(tv.shape());
        }

        Map<String, ModpackBlockMatcher.TagMaterialSelection> selections = new LinkedHashMap<>();
        for (Map.Entry<String, java.util.Set<BlockShape>> e : shapesByTag.entrySet()) {
            String tag = e.getKey();
            PaletteEntry pe = palette.get(tag);
            String hex = pe != null ? pe.hexColor() : "#A89880";
            ModpackBlockMatcher.TextureFeel feel = pe != null
                    ? pe.feel()
                    : ModpackBlockMatcher.TextureFeel.parse(guessFeelName(tag));
            boolean variation = pe != null && pe.variation();
            ModpackBlockMatcher.Scope scope = pe != null && pe.scope() != null ? pe.scope() : defaultScope;
            selections.put(tag, ModpackBlockMatcher.matchCoherentFamilyForTag(
                    tag, e.getValue(), hex, feel, scope, variation, acquiredBlocks));
        }

        // 2. Resolve each voxel to its BlockState
        Map<BlockPos, BlockState> out = new HashMap<>(voxels.size());
        for (Map.Entry<BlockPos, VoxelScriptEngine.TaggedVoxel> e : voxels.entrySet()) {
            BlockPos pos = e.getKey();
            VoxelScriptEngine.TaggedVoxel tv = e.getValue();
            if (tv.shape() == BlockShape.AIR) {
                out.put(pos, Blocks.AIR.defaultBlockState());
                continue;
            }
            if (tv.shape() == BlockShape.DECOR) {
                Block decorBlock = ModpackBlockMatcher.resolveDecorBlock(tv.partTag());
                BlockState state = ModpackBlockMatcher.resolveVoxelState(
                        List.of(decorBlock), false, pos.getX(), pos.getY(), pos.getZ(), tv);
                out.put(pos, state);
                continue;
            }

            PaletteEntry pe = palette.get(tv.partTag());
            boolean variation = pe != null && pe.variation();
            ModpackBlockMatcher.TagMaterialSelection sel = selections.get(tv.partTag());
            List<Block> candidates = (sel != null && sel.blocksByShape().containsKey(tv.shape()))
                    ? sel.blocksByShape().get(tv.shape())
                    : List.of(Blocks.STONE_BRICKS);

            BlockState state = ModpackBlockMatcher.resolveVoxelState(
                    candidates, variation, pos.getX(), pos.getY(), pos.getZ(), tv);
            out.put(pos, state);
        }

        // 3. Adjacency-aware check (doors, hanging lanterns, fences/walls connection hints)
        List<String> warnings = new ArrayList<>();
        for (Map.Entry<BlockPos, VoxelScriptEngine.TaggedVoxel> e : voxels.entrySet()) {
            BlockPos pos = e.getKey();
            VoxelScriptEngine.TaggedVoxel tv = e.getValue();
            if (tv.shape() == BlockShape.LANTERN && tv.openOrHanging()) {
                BlockState above = out.get(pos.above());
                if (above == null || above.isAir()) {
                    warnings.add("Hanging lantern at " + pos.toShortString() + " has no ceiling/chain directly above.");
                }
            } else if (tv.shape() == BlockShape.DOOR && !tv.topHalf()) {
                BlockState below = out.get(pos.below());
                if (below != null && below.isAir()) {
                    warnings.add("Door base at " + pos.toShortString() + " sits on air.");
                }
            }
        }
        return new CompiledPaintResult(out, selections, warnings);
    }

    /**
     * Showcase procedural VoxelScript demo utilizing the full 16-shape catalog:
     * grounded stone retaining wall, pillar logs, upside-down roof eaves, glass panes with
     * trapdoor shutters & slab flower sills, potted flowers, hanging lantern on chain, and stone chimney.
     */
    public static DemoBundle buildDemoStructure(@Nullable Level level, SelectionBox innerBox, int groundYLocal) {
        String script = """
                let baseY = clamp(%d, 0, max(0, SY - 8));
                let x0 = SX >= 10 ? 1 : 0;
                let x1 = SX - 1 - x0;
                let z0 = SZ >= 10 ? 1 : 0;
                let z1 = SZ - 1 - z0;
                let hasDeck = (z1 - z0) >= 6;
                let hz1 = hasDeck ? z1 - 2 : z1;
                let wallH = clamp(SY - baseY - 5, 3, 5);
                let roofY = baseY + wallH + 1;

                clear(x0, baseY + 1, z0, x1, min(SY - 1, roofY + 5), z1);

                // Grounded stone foundation & timber corner pillars
                for (let x = x0; x <= x1; x++) {
                  for (let z = z0; z <= hz1; z++) {
                    if (x == x0 || x == x1 || z == z0 || z == hz1) {
                      let isCorner = (x == x0 || x == x1) && (z == z0 || z == hz1);
                      pillarDown(x, baseY - 1, z, isCorner ? "frame" : "foundation");
                    }
                    set(x, baseY, z, (x == x0 || x == x1 || z == z0 || z == hz1) ? "foundation" : "floor");
                  }
                }

                // Scenic hillside terrace with fences, stilts & hanging lantern
                if (hasDeck) {
                  for (let x = x0; x <= x1; x++) {
                    for (let z = hz1 + 1; z <= z1; z++) {
                      set(x, baseY, z, "terrace");
                      if (x == x0 || x == x1 || z == z1) {
                        fence(x, baseY + 1, z, "fence");
                      }
                      if ((x == x0 || x == x1) && z == z1) {
                        pillarDown(x, baseY - 1, z, "frame");
                        pillar(x, baseY + 1, z, "frame", "y");
                        lantern(x, baseY + 2, z, false, "light");
                      }
                    }
                  }
                }

                // Walls with timber pillars
                for (let y = baseY + 1; y <= baseY + wallH; y++) {
                  for (let x = x0; x <= x1; x++) {
                    for (let z = z0; z <= hz1; z++) {
                      let onEdge = (x == x0 || x == x1 || z == z0 || z == hz1);
                      if (onEdge) {
                        let isCorner = (x == x0 || x == x1) && (z == z0 || z == hz1);
                        if (isCorner) pillar(x, y, z, "frame", "y");
                        else if (y == baseY + wallH) pillar(x, y, z, "frame", (z == z0 || z == hz1) ? "x" : "z");
                        else set(x, y, z, "wall");
                      }
                    }
                  }
                }

                // Entrance door + hanging porch lantern
                let midX = floor((x0 + x1) / 2);
                let midZ = floor((z0 + hz1) / 2);
                door(midX, baseY + 1, hz1, "door", "north");
                if (hz1 + 1 < SZ && baseY + 3 < SY) {
                  slab(midX, baseY + 3, hz1 + 1, "roof", "top");
                  lantern(midX, baseY + 2, hz1 + 1, true, "light");
                }

                // Recessed glass pane windows with trapdoor shutters & flower sill
                if (wallH >= 3) {
                  pane(x0, baseY + 2, midZ, "window");
                  pane(x1, baseY + 2, midZ, "window");
                  pane(midX, baseY + 2, z0, "window");
                  if (x0 - 1 >= 0) {
                    slab(x0 - 1, baseY + 1, midZ, "shutter", "top");
                    pot(x0 - 1, baseY + 2, midZ);
                    trapdoor(x0 - 1, baseY + 2, max(0, midZ - 1), "shutter", "west", true, "bottom");
                  }
                  if (x1 + 1 < SX) {
                    slab(x1 + 1, baseY + 1, midZ, "shutter", "top");
                    pot(x1 + 1, baseY + 2, midZ);
                    trapdoor(x1 + 1, baseY + 2, max(0, midZ - 1), "shutter", "east", true, "bottom");
                  }
                }

                // Overhanging gable roof with upside-down eave brackets
                let rx0 = max(0, x0 - 1);
                let rx1 = min(SX - 1, x1 + 1);
                let rz0 = max(0, z0 - 1);
                let rz1 = min(SZ - 1, hz1 + 1);
                let halfSpan = floor((rz1 - rz0) / 2);
                for (let step = 0; step <= halfSpan; step++) {
                  let y = roofY + step;
                  if (y >= SY) break;
                  let zl = rz0 + step;
                  let zh = rz1 - step;
                  for (let x = rx0; x <= rx1; x++) {
                    if (zl == zh) {
                      slab(x, y, zl, "roof", "bottom");
                    } else {
                      stairs(x, y, zl, "roof", "south", "bottom");
                      stairs(x, y, zh, "roof", "north", "bottom");
                      if (step == 0 && y - 1 >= 0 && (x == rx0 || x == rx1)) {
                        stairs(x, y - 1, zl, "roof", "north", "top");
                        stairs(x, y - 1, zh, "roof", "south", "top");
                      }
                      if ((x == x0 || x == x1) && zl + 1 < zh) {
                        for (let gz = zl + 1; gz < zh; gz++) set(x, y, gz, "wall");
                      }
                    }
                  }
                }

                // Stone chimney with slender stone wall cap
                let chimTop = min(SY - 1, roofY + halfSpan + 1);
                for (let cy = baseY + 1; cy < chimTop; cy++) {
                  set(x0, cy, z0, "chimney");
                }
                wall(x0, chimTop, z0, "chimney");
                """.formatted(groundYLocal);

        VoxelScriptEngine.ScriptResult result = VoxelScriptEngine.execute(script, innerBox, level);

        Map<String, PaletteEntry> palette = new LinkedHashMap<>();
        palette.put("foundation", new PaletteEntry("#6E7378", ModpackBlockMatcher.TextureFeel.STONE, true));
        palette.put("chimney", new PaletteEntry("#5A5E63", ModpackBlockMatcher.TextureFeel.STONE, true));
        palette.put("wall", new PaletteEntry("#D8C7A8", ModpackBlockMatcher.TextureFeel.PLASTER, true));
        palette.put("frame", new PaletteEntry("#4E3524", ModpackBlockMatcher.TextureFeel.WOOD, false));
        palette.put("shutter", new PaletteEntry("#5C3D24", ModpackBlockMatcher.TextureFeel.WOOD, false));
        palette.put("floor", new PaletteEntry("#9C7649", ModpackBlockMatcher.TextureFeel.WOOD, false));
        palette.put("terrace", new PaletteEntry("#7B5A38", ModpackBlockMatcher.TextureFeel.WOOD, false));
        palette.put("fence", new PaletteEntry("#8B6842", ModpackBlockMatcher.TextureFeel.WOOD, false));
        palette.put("roof", new PaletteEntry("#3A4958", ModpackBlockMatcher.TextureFeel.STONE, true));
        palette.put("window", new PaletteEntry("#A6D8E8", ModpackBlockMatcher.TextureFeel.GLASS, false));
        palette.put("door", new PaletteEntry("#6E4B2A", ModpackBlockMatcher.TextureFeel.WOOD, false));
        palette.put("light", new PaletteEntry("#FFD87A", ModpackBlockMatcher.TextureFeel.METAL, false));

        return new DemoBundle(
                "Hillside Timber Lodge",
                "Procedural 16-shape VoxelScript lodge (upside-down eaves, shutters, flower sills, stone chimney & grounded foundation).",
                result,
                palette
        );
    }

    public static BlueprintData computeDiffBlueprint(
            Level level,
            SelectionBox innerBox,
            String title,
            Map<BlockPos, BlockState> plannedLocalBlocks
    ) {
        List<BlueprintData.BlockChange> changes = new ArrayList<>();
        for (Map.Entry<BlockPos, BlockState> entry : plannedLocalBlocks.entrySet()) {
            BlockPos local = entry.getKey();
            BlockState plannedState = entry.getValue();
            BlockPos worldPos = innerBox.min().offset(local.getX(), local.getY(), local.getZ());
            BlockState realState = level.getBlockState(worldPos);
            if (!plannedState.equals(realState)) {
                changes.add(new BlueprintData.BlockChange(
                        local.getX(),
                        local.getY(),
                        local.getZ(),
                        BlockStateUtil.serialize(plannedState)
                ));
            }
        }

        changes.sort(Comparator.comparingInt(BlueprintData.BlockChange::dy)
                .thenComparingInt(BlueprintData.BlockChange::dx)
                .thenComparingInt(BlueprintData.BlockChange::dz));

        return new BlueprintData(
                title == null || title.isBlank() ? "AI Blueprint" : title,
                innerBox.min(),
                innerBox.sizeX(),
                innerBox.sizeY(),
                innerBox.sizeZ(),
                changes
        );
    }
}
