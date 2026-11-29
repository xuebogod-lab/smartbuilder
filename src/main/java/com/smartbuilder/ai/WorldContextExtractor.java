package com.smartbuilder.ai;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.smartbuilder.data.SelectionBox;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.block.state.BlockState;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

public final class WorldContextExtractor {

    private WorldContextExtractor() {}

    public record ExtractedContext(
            String jsonSummary,
            int suggestedGroundYLocal,
            int minGroundYLocal,
            int maxGroundYLocal,
            boolean hasWater
    ) {}

    /**
     * Returns true if this block is foliage, tree trunk, snow layer, grass, flower, etc.
     * that should NOT be treated as the solid ground surface.
     */
    public static boolean isVegetationOrNonGround(BlockState state) {
        if (state.isAir()) return true;
        if (!state.getFluidState().isEmpty()) return false; // water/lava handled explicitly
        if (state.is(BlockTags.LEAVES)
                || state.is(BlockTags.LOGS)
                || state.is(BlockTags.SAPLINGS)
                || state.is(BlockTags.FLOWERS)
                || state.is(BlockTags.REPLACEABLE)
                || state.is(BlockTags.SNOW)) {
            return true;
        }
        return !state.blocksMotion();
    }

    /**
     * Finds the true solid ground surface Y (in world coordinates) inside [minY, maxY],
     * ignoring trees, leaves, tall grass, and fluids. Returns minY - 1 if none found.
     */
    public static int findSolidGroundWorldY(Level level, int wx, int wz, int minY, int maxY) {
        for (int wy = maxY; wy >= minY; wy--) {
            BlockState state = level.getBlockState(new BlockPos(wx, wy, wz));
            if (state.getFluidState().isEmpty() && !isVegetationOrNonGround(state)) {
                return wy;
            }
        }
        return minY - 1;
    }

    public static ExtractedContext extract(Level level, SelectionBox outer, SelectionBox inner) {
        JsonObject root = new JsonObject();

        // Dimensions
        JsonArray outerSize = new JsonArray();
        outerSize.add(outer.sizeX());
        outerSize.add(outer.sizeY());
        outerSize.add(outer.sizeZ());
        root.add("outer_context_size", outerSize);

        JsonArray innerSize = new JsonArray();
        innerSize.add(inner.sizeX());
        innerSize.add(inner.sizeY());
        innerSize.add(inner.sizeZ());
        root.add("inner_build_size", innerSize);

        JsonArray innerOffsetInOuter = new JsonArray();
        innerOffsetInOuter.add(inner.min().getX() - outer.min().getX());
        innerOffsetInOuter.add(inner.min().getY() - outer.min().getY());
        innerOffsetInOuter.add(inner.min().getZ() - outer.min().getZ());
        root.add("inner_offset_inside_outer", innerOffsetInOuter);

        // Biome at center of inner box
        BlockPos center = new BlockPos(
                (inner.min().getX() + inner.max().getX()) / 2,
                (inner.min().getY() + inner.max().getY()) / 2,
                (inner.min().getZ() + inner.max().getZ()) / 2
        );
        Holder<Biome> biomeHolder = level.getBiome(center);
        String biomeName = biomeHolder.unwrapKey().map(k -> k.location().toString()).orElse("minecraft:plains");
        root.addProperty("biome", biomeName);

        // Sample palette inside outer box
        Map<String, Integer> blockCounts = new HashMap<>();
        int stepX = Math.max(1, outer.sizeX() / 24);
        int stepZ = Math.max(1, outer.sizeZ() / 24);
        int stepY = Math.max(1, outer.sizeY() / 24);

        for (int x = outer.min().getX(); x <= outer.max().getX(); x += stepX) {
            for (int z = outer.min().getZ(); z <= outer.max().getZ(); z += stepZ) {
                for (int y = outer.min().getY(); y <= outer.max().getY(); y += stepY) {
                    BlockState state = level.getBlockState(new BlockPos(x, y, z));
                    if (!state.isAir()) {
                        String id = BuiltInRegistries.BLOCK.getKey(state.getBlock()).toString();
                        blockCounts.merge(id, 1, Integer::sum);
                    }
                }
            }
        }

        JsonArray paletteArr = new JsonArray();
        blockCounts.entrySet().stream()
                .sorted(Map.Entry.<String, Integer>comparingByValue(Comparator.reverseOrder()))
                .limit(18)
                .forEach(entry -> {
                    JsonObject item = new JsonObject();
                    item.addProperty("block", entry.getKey());
                    item.addProperty("count", entry.getValue());
                    paletteArr.add(item);
                });
        root.add("surrounding_palette", paletteArr);

        // Detailed ground & water analysis inside inner box (ignoring trees/leaves!)
        List<Integer> surfaceYs = new ArrayList<>();
        boolean hasWater = false;
        int waterSurfaceY = -1;
        int innerGridCols = Math.min(10, inner.sizeX());
        int innerGridRows = Math.min(10, inner.sizeZ());
        JsonArray innerHeightGrid = new JsonArray();
        JsonArray innerSurfaceTypeGrid = new JsonArray();

        // Track average height per side to detect slope direction
        double northSum = 0, southSum = 0, westSum = 0, eastSum = 0;
        int northCnt = 0, southCnt = 0, westCnt = 0, eastCnt = 0;

        for (int rz = 0; rz < innerGridRows; rz++) {
            JsonArray hRow = new JsonArray();
            StringBuilder typeRow = new StringBuilder();
            int wz = inner.min().getZ() + (innerGridRows == 1 ? 0 : (rz * (inner.sizeZ() - 1)) / (innerGridRows - 1));
            for (int cx = 0; cx < innerGridCols; cx++) {
                int wx = inner.min().getX() + (innerGridCols == 1 ? 0 : (cx * (inner.sizeX() - 1)) / (innerGridCols - 1));
                int groundWy = findSolidGroundWorldY(level, wx, wz, outer.min().getY(), inner.max().getY());
                int relY = groundWy >= outer.min().getY() ? (groundWy - inner.min().getY()) : -1;

                // Check for water above ground
                boolean columnWater = false;
                for (int wy = inner.max().getY(); wy >= Math.max(inner.min().getY(), groundWy + 1); wy--) {
                    BlockState s = level.getBlockState(new BlockPos(wx, wy, wz));
                    if (!s.getFluidState().isEmpty()) {
                        columnWater = true;
                        hasWater = true;
                        waterSurfaceY = Math.max(waterSurfaceY, wy - inner.min().getY());
                        break;
                    }
                }

                hRow.add(relY);
                if (columnWater) {
                    typeRow.append('W');
                } else if (relY < 0) {
                    typeRow.append('.');
                } else {
                    BlockState groundState = level.getBlockState(new BlockPos(wx, groundWy, wz));
                    String id = BuiltInRegistries.BLOCK.getKey(groundState.getBlock()).getPath();
                    if (id.contains("stone") || id.contains("cobble") || id.contains("deepslate") || id.contains("gravel")) {
                        typeRow.append('S');
                    } else if (id.contains("plank") || id.contains("brick") || id.contains("path")) {
                        typeRow.append('B');
                    } else {
                        typeRow.append('G');
                    }
                }

                if (relY >= 0) {
                    surfaceYs.add(relY);
                    if (rz == 0) { northSum += relY; northCnt++; }
                    if (rz == innerGridRows - 1) { southSum += relY; southCnt++; }
                    if (cx == 0) { westSum += relY; westCnt++; }
                    if (cx == innerGridCols - 1) { eastSum += relY; eastCnt++; }
                }
            }
            innerHeightGrid.add(hRow);
            innerSurfaceTypeGrid.add(typeRow.toString());
        }

        int minGroundY = 0;
        int maxGroundY = 0;
        int medianGroundY = 0;
        if (!surfaceYs.isEmpty()) {
            surfaceYs.sort(Integer::compareTo);
            minGroundY = surfaceYs.get(0);
            maxGroundY = surfaceYs.get(surfaceYs.size() - 1);
            medianGroundY = surfaceYs.get(surfaceYs.size() / 2);
        }

        root.addProperty("inner_ground_min_y_local", minGroundY);
        root.addProperty("inner_ground_median_y_local", medianGroundY);
        root.addProperty("inner_ground_max_y_local", maxGroundY);
        root.addProperty("inner_ground_y_local", medianGroundY);
        root.addProperty("terrain_elevation_diff", maxGroundY - minGroundY);
        root.addProperty("has_water", hasWater);
        if (hasWater) {
            root.addProperty("water_surface_y_local", waterSurfaceY);
        }

        // Slope hint for AI
        String slopeHint = "flat";
        if (maxGroundY - minGroundY >= 2) {
            double nAvg = northCnt > 0 ? northSum / northCnt : medianGroundY;
            double sAvg = southCnt > 0 ? southSum / southCnt : medianGroundY;
            double wAvg = westCnt > 0 ? westSum / westCnt : medianGroundY;
            double eAvg = eastCnt > 0 ? eastSum / eastCnt : medianGroundY;
            String ns = Math.abs(nAvg - sAvg) >= 1.0 ? (nAvg > sAvg ? "higher_north_sloping_south" : "higher_south_sloping_north") : "";
            String ew = Math.abs(wAvg - eAvg) >= 1.0 ? (wAvg > eAvg ? "higher_west_sloping_east" : "higher_east_sloping_west") : "";
            slopeHint = (ns + " " + ew).trim();
            if (slopeHint.isEmpty()) slopeHint = "uneven_hillside";
        }
        root.addProperty("slope_profile", slopeHint);
        root.add("inner_ground_heightmap_local", innerHeightGrid);
        root.add("inner_surface_types_legend_G_grass_S_stone_W_water_B_built", innerSurfaceTypeGrid);

        // Downsampled heightmap of outer context (max 12x12, also ignoring trees!)
        int hmCols = Math.min(12, outer.sizeX());
        int hmRows = Math.min(12, outer.sizeZ());
        JsonArray hmGrid = new JsonArray();
        for (int rz = 0; rz < hmRows; rz++) {
            JsonArray row = new JsonArray();
            int wz = outer.min().getZ() + (hmRows == 1 ? 0 : (rz * (outer.sizeZ() - 1)) / (hmRows - 1));
            for (int cx = 0; cx < hmCols; cx++) {
                int wx = outer.min().getX() + (hmCols == 1 ? 0 : (cx * (outer.sizeX() - 1)) / (hmCols - 1));
                int wy = findSolidGroundWorldY(level, wx, wz, outer.min().getY(), outer.max().getY());
                row.add(wy >= outer.min().getY() ? (wy - inner.min().getY()) : -1);
            }
            hmGrid.add(row);
        }
        root.add("outer_ground_heightmap_rel_to_inner_min_y", hmGrid);

        return new ExtractedContext(root.toString(), medianGroundY, minGroundY, maxGroundY, hasWater);
    }
}
