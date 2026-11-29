package com.smartbuilder.ai;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.smartbuilder.data.BlockStateUtil;
import com.smartbuilder.data.BlueprintData;
import com.smartbuilder.data.SelectionBox;
import net.minecraft.core.BlockPos;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.DoorBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.DoubleBlockHalf;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

public final class BlueprintDslCompiler {

    private BlueprintDslCompiler() {}

    public record PaletteEntry(
            String hexColor,
            ModpackBlockMatcher.MaterialCategory category,
            boolean variation
    ) {}

    public record DemoBundle(
            String title,
            String summary,
            VoxelScriptEngine.ScriptResult shapeResult,
            Map<String, PaletteEntry> defaultPalette
    ) {}

    public static String extractJsonObject(String raw) {
        if (raw == null) {
            throw new IllegalArgumentException("Empty AI response");
        }
        String trimmed = raw.trim();
        int firstBrace = trimmed.indexOf('{');
        int lastBrace = trimmed.lastIndexOf('}');
        if (firstBrace >= 0 && lastBrace > firstBrace) {
            return trimmed.substring(firstBrace, lastBrace + 1);
        }
        throw new IllegalArgumentException("No JSON object found in AI response");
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
                String mat = obj.has("material") ? obj.get("material").getAsString() : guessCategoryName(tag);
                boolean variation = obj.has("variation") && obj.get("variation").getAsBoolean();
                map.put(tag, new PaletteEntry(color, ModpackBlockMatcher.MaterialCategory.parse(mat), variation));
            } else if (val.isJsonPrimitive()) {
                // Simple "#RRGGBB" shorthand
                map.put(tag, new PaletteEntry(
                        val.getAsString(),
                        ModpackBlockMatcher.MaterialCategory.parse(guessCategoryName(tag)),
                        false
                ));
            }
        }
        return map;
    }

    private static String guessCategoryName(String tag) {
        if (tag.contains("roof") || tag.contains("stair")) return "roof_stairs";
        if (tag.contains("slab") || tag.contains("ridge")) return "slab";
        if (tag.contains("frame") || tag.contains("pillar") || tag.contains("log") || tag.contains("stilt")) return "wood_log";
        if (tag.contains("floor") || tag.contains("deck") || tag.contains("terrace") || tag.contains("wood")) return "wood_planks";
        if (tag.contains("window") || tag.contains("glass")) return "glass";
        if (tag.contains("light") || tag.contains("lamp") || tag.contains("lantern")) return "light";
        if (tag.contains("fence") || tag.contains("rail")) return "fence";
        if (tag.contains("door")) return "door";
        if (tag.contains("leaf") || tag.contains("foliage") || tag.contains("bush")) return "leaves";
        if (tag.contains("foundation") || tag.contains("chimney") || tag.contains("stone") || tag.contains("base")) return "stone";
        return "plaster_or_wall";
    }

    /**
     * Stage 1 Whitebox preview renderer: clean architectural clay/quartz maquette
     * so the player can evaluate silhouette, slope grounding, and proportions before painting.
     */
    public static Map<BlockPos, BlockState> renderWhitebox(Map<BlockPos, VoxelScriptEngine.TaggedVoxel> voxels) {
        Map<BlockPos, BlockState> out = new HashMap<>(voxels.size());
        for (Map.Entry<BlockPos, VoxelScriptEngine.TaggedVoxel> e : voxels.entrySet()) {
            BlockPos pos = e.getKey();
            VoxelScriptEngine.TaggedVoxel tv = e.getValue();
            String tag = tv.partTag();
            if ("air".equals(tag)) {
                out.put(pos, Blocks.AIR.defaultBlockState());
                continue;
            }
            BlockState state;
            if (tag.contains("window") || tag.contains("glass")) {
                state = Blocks.LIGHT_GRAY_STAINED_GLASS.defaultBlockState();
            } else if (tag.contains("light") || tag.contains("lamp")) {
                state = Blocks.SEA_LANTERN.defaultBlockState();
            } else if (tag.contains("door")) {
                state = Blocks.IRON_DOOR.defaultBlockState();
                if (tv.facing() != null && tv.facing().getAxis().isHorizontal()) {
                    state = state.setValue(DoorBlock.FACING, tv.facing());
                }
                state = state.setValue(DoorBlock.HALF, tv.isUpperDoor() ? DoubleBlockHalf.UPPER : DoubleBlockHalf.LOWER);
            } else if (tag.contains("roof") || tv.facing() != null) {
                state = ModpackBlockMatcher.resolveState(List.of(Blocks.QUARTZ_STAIRS), false, pos.getX(), pos.getY(), pos.getZ(), tv.facing());
            } else if (tag.contains("fence") || tag.contains("rail")) {
                state = Blocks.BIRCH_FENCE.defaultBlockState();
            } else if (tag.contains("foundation") || tag.contains("base") || tag.contains("chimney")) {
                state = Blocks.SMOOTH_STONE.defaultBlockState();
            } else if (tag.contains("frame") || tag.contains("pillar") || tag.contains("stilt")) {
                state = Blocks.LIGHT_GRAY_CONCRETE.defaultBlockState();
            } else {
                state = Blocks.WHITE_CONCRETE.defaultBlockState();
            }
            out.put(pos, state);
        }
        return out;
    }

    /**
     * Stage 2 Painted renderer: maps each partTag's RGB + material category to real blocks
     * from the active Modpack scope (All Mods / Vanilla Only / Player Inventory Only).
     */
    public static Map<BlockPos, BlockState> renderPainted(
            Map<BlockPos, VoxelScriptEngine.TaggedVoxel> voxels,
            Map<String, PaletteEntry> palette,
            ModpackBlockMatcher.Scope scope,
            @Nullable Player player
    ) {
        Map<String, List<Block>> resolvedCandidates = new HashMap<>();
        Map<String, Boolean> resolvedVariation = new HashMap<>();

        for (Map.Entry<String, PaletteEntry> entry : palette.entrySet()) {
            PaletteEntry pe = entry.getValue();
            List<Block> matched = ModpackBlockMatcher.matchBlocks(
                    pe.hexColor(), pe.category(), scope, player, pe.variation() ? 3 : 1);
            resolvedCandidates.put(entry.getKey(), matched);
            resolvedVariation.put(entry.getKey(), pe.variation());
        }

        Map<BlockPos, BlockState> out = new HashMap<>(voxels.size());
        for (Map.Entry<BlockPos, VoxelScriptEngine.TaggedVoxel> e : voxels.entrySet()) {
            BlockPos pos = e.getKey();
            VoxelScriptEngine.TaggedVoxel tv = e.getValue();
            String tag = tv.partTag();
            if ("air".equals(tag)) {
                out.put(pos, Blocks.AIR.defaultBlockState());
                continue;
            }

            List<Block> candidates = resolvedCandidates.get(tag);
            boolean variation = resolvedVariation.getOrDefault(tag, false);
            if (candidates == null) {
                // Auto-fallback if AI introduced a tag not listed in palette
                ModpackBlockMatcher.MaterialCategory fallbackCat =
                        ModpackBlockMatcher.MaterialCategory.parse(guessCategoryName(tag));
                candidates = ModpackBlockMatcher.matchBlocks("#A89880", fallbackCat, scope, player, 1);
                resolvedCandidates.put(tag, candidates);
            }

            BlockState state = ModpackBlockMatcher.resolveState(
                    candidates, variation, pos.getX(), pos.getY(), pos.getZ(), tv.facing());

            if (state.getBlock() instanceof DoorBlock) {
                state = state.setValue(DoorBlock.HALF, tv.isUpperDoor() ? DoubleBlockHalf.UPPER : DoubleBlockHalf.LOWER);
            }
            out.put(pos, state);
        }
        return out;
    }

    /**
     * Built-in procedural VoxelScript demo: organic hillside lodge with grounded stone foundation,
     * overhanging curved gable roof, scenic deck terrace, chimney, and warm lanterns.
     */
    public static DemoBundle buildDemoStructure(@Nullable Level level, SelectionBox innerBox, int groundYLocal) {
        String script = """
                let baseY = clamp(%d, 0, max(0, SY - 7));
                let x0 = SX >= 10 ? 1 : 0;
                let x1 = SX - 1 - x0;
                let z0 = SZ >= 10 ? 1 : 0;
                let z1 = SZ - 1 - z0;
                let hasDeck = (z1 - z0) >= 6;
                let hz1 = hasDeck ? z1 - 2 : z1;
                let wallH = clamp(SY - baseY - 5, 3, 5);
                let roofY = baseY + wallH + 1;

                // Clear vegetation inside building envelope
                clear(x0, baseY + 1, z0, x1, min(SY - 1, roofY + 4), z1);

                // Grounded stone foundation & corner stilts down to real hillside
                for (let x = x0; x <= x1; x++) {
                  for (let z = z0; z <= hz1; z++) {
                    if (x == x0 || x == x1 || z == z0 || z == hz1) {
                      let isCorner = (x == x0 || x == x1) && (z == z0 || z == hz1);
                      pillarDown(x, baseY - 1, z, isCorner ? "frame" : "foundation");
                    }
                    set(x, baseY, z, (x == x0 || x == x1 || z == z0 || z == hz1) ? "foundation" : "floor");
                  }
                }

                // Scenic hillside terrace with wooden stilts
                if (hasDeck) {
                  for (let x = x0; x <= x1; x++) {
                    for (let z = hz1 + 1; z <= z1; z++) {
                      set(x, baseY, z, "terrace");
                      if (x == x0 || x == x1 || z == z1) {
                        set(x, baseY + 1, z, "fence");
                      }
                      if ((x == x0 || x == x1) && z == z1) {
                        pillarDown(x, baseY - 1, z, "frame");
                      }
                    }
                  }
                }

                // Walls & recessed timber frame
                for (let y = baseY + 1; y <= baseY + wallH; y++) {
                  for (let x = x0; x <= x1; x++) {
                    for (let z = z0; z <= hz1; z++) {
                      let onEdge = (x == x0 || x == x1 || z == z0 || z == hz1);
                      if (onEdge) {
                        let isCorner = (x == x0 || x == x1) && (z == z0 || z == hz1);
                        let isTopBeam = (y == baseY + wallH);
                        set(x, y, z, (isCorner || isTopBeam) ? "frame" : "wall");
                      }
                    }
                  }
                }

                // Entrance door & lanterns
                let midX = floor((x0 + x1) / 2);
                let midZ = floor((z0 + hz1) / 2);
                door(midX, baseY + 1, hz1, "north");
                if (midX - 1 > x0) set(midX - 1, baseY + 2, min(SZ - 1, hz1 + 1), "light");
                if (midX + 1 < x1) set(midX + 1, baseY + 2, min(SZ - 1, hz1 + 1), "light");

                // Panoramic windows
                for (let wy = baseY + 2; wy <= min(baseY + wallH - 1, baseY + 3); wy++) {
                  set(x0, wy, midZ, "window");
                  set(x1, wy, midZ, "window");
                  set(midX, wy, z0, "window");
                }

                // Overhanging gable roof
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
                      set(x, y, zl, "roof_ridge");
                    } else {
                      stairs(x, y, zl, "roof", "south");
                      stairs(x, y, zh, "roof", "north");
                      if ((x == x0 || x == x1) && zl + 1 < zh) {
                        for (let gz = zl + 1; gz < zh; gz++) set(x, y, gz, "wall");
                      }
                    }
                  }
                }

                // Stone chimney on the uphill corner
                for (let cy = baseY + 1; cy <= min(SY - 1, roofY + halfSpan + 1); cy++) {
                  set(x0, cy, z0, "chimney");
                }
                """.formatted(groundYLocal);

        VoxelScriptEngine.ScriptResult result = VoxelScriptEngine.execute(script, innerBox, level);

        Map<String, PaletteEntry> palette = new LinkedHashMap<>();
        palette.put("foundation", new PaletteEntry("#6E7378", ModpackBlockMatcher.MaterialCategory.STONE, true));
        palette.put("chimney", new PaletteEntry("#5A5E63", ModpackBlockMatcher.MaterialCategory.STONE, true));
        palette.put("wall", new PaletteEntry("#D8C7A8", ModpackBlockMatcher.MaterialCategory.PLASTER_OR_WALL, true));
        palette.put("frame", new PaletteEntry("#4E3524", ModpackBlockMatcher.MaterialCategory.WOOD_LOG, false));
        palette.put("floor", new PaletteEntry("#9C7649", ModpackBlockMatcher.MaterialCategory.WOOD_PLANKS, false));
        palette.put("terrace", new PaletteEntry("#7B5A38", ModpackBlockMatcher.MaterialCategory.WOOD_PLANKS, false));
        palette.put("fence", new PaletteEntry("#8B6842", ModpackBlockMatcher.MaterialCategory.FENCE, false));
        palette.put("roof", new PaletteEntry("#3A4958", ModpackBlockMatcher.MaterialCategory.ROOF_STAIRS, true));
        palette.put("roof_ridge", new PaletteEntry("#323F4D", ModpackBlockMatcher.MaterialCategory.SLAB, false));
        palette.put("window", new PaletteEntry("#A6D8E8", ModpackBlockMatcher.MaterialCategory.GLASS, false));
        palette.put("door", new PaletteEntry("#6E4B2A", ModpackBlockMatcher.MaterialCategory.DOOR, false));
        palette.put("light", new PaletteEntry("#FFD87A", ModpackBlockMatcher.MaterialCategory.LIGHT, false));

        return new DemoBundle(
                "Hillside Timber Lodge",
                "Procedural VoxelScript hillside lodge (whitebox + auto-matched modpack palette).",
                result,
                palette
        );
    }

    /**
     * Computes exact diff between the AI preview map inside innerBox and the actual Minecraft world.
     */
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
