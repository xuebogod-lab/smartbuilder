package com.smartbuilder.ai;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.smartbuilder.data.SelectionBox;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.registries.BuiltInRegistries;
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
            int suggestedGroundYLocal
    ) {}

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

        // Sample palette & heightmap inside outer box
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

        // Estimate ground level inside inner box (relative to inner.min.y)
        List<Integer> surfaceYs = new ArrayList<>();
        int innerStepX = Math.max(1, inner.sizeX() / 12);
        int innerStepZ = Math.max(1, inner.sizeZ() / 12);
        for (int x = inner.min().getX(); x <= inner.max().getX(); x += innerStepX) {
            for (int z = inner.min().getZ(); z <= inner.max().getZ(); z += innerStepZ) {
                int topY = -1;
                for (int y = inner.max().getY(); y >= inner.min().getY(); y--) {
                    BlockState state = level.getBlockState(new BlockPos(x, y, z));
                    if (!state.isAir() && state.getFluidState().isEmpty()) {
                        topY = y - inner.min().getY();
                        break;
                    }
                }
                if (topY >= 0) {
                    surfaceYs.add(topY);
                }
            }
        }

        int suggestedGroundY = 0;
        if (!surfaceYs.isEmpty()) {
            surfaceYs.sort(Integer::compareTo);
            suggestedGroundY = surfaceYs.get(surfaceYs.size() / 2);
        }
        root.addProperty("inner_ground_y_local", suggestedGroundY);

        // Downsampled heightmap of outer context (max 12x12)
        int hmCols = Math.min(12, outer.sizeX());
        int hmRows = Math.min(12, outer.sizeZ());
        JsonArray hmGrid = new JsonArray();
        for (int rz = 0; rz < hmRows; rz++) {
            JsonArray row = new JsonArray();
            int wz = outer.min().getZ() + (hmRows == 1 ? 0 : (rz * (outer.sizeZ() - 1)) / (hmRows - 1));
            for (int cx = 0; cx < hmCols; cx++) {
                int wx = outer.min().getX() + (hmCols == 1 ? 0 : (cx * (outer.sizeX() - 1)) / (hmCols - 1));
                int topRel = -1;
                for (int wy = outer.max().getY(); wy >= outer.min().getY(); wy--) {
                    BlockState s = level.getBlockState(new BlockPos(wx, wy, wz));
                    if (!s.isAir()) {
                        topRel = wy - inner.min().getY();
                        break;
                    }
                }
                row.add(topRel);
            }
            hmGrid.add(row);
        }
        root.add("outer_heightmap_rel_to_inner_min_y", hmGrid);

        return new ExtractedContext(root.toString(), suggestedGroundY);
    }
}
