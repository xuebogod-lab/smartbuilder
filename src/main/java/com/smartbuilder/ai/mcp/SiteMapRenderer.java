package com.smartbuilder.ai.mcp;

import com.google.gson.JsonObject;
import com.smartbuilder.ai.VoxelScriptEngine.BlockShape;
import com.smartbuilder.ai.VoxelScriptEngine.TaggedVoxel;
import com.smartbuilder.ai.master.LayeredVoxelStore;
import com.smartbuilder.ai.master.MasterPlan;
import com.smartbuilder.ai.master.TerrainSnapshot;
import com.smartbuilder.ai.master.WorldReference;
import com.smartbuilder.data.SelectionBox;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.level.block.state.BlockState;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Generates a compact top-down ASCII feature & elevation map for fast Agent-native site orientation.
 */
public final class SiteMapRenderer {
    private static final String STEP_SYMBOLS = "123456789ABCDEFGHIJKLMNOPQRSTUVWXYZ";
    private static final String ELEV_SYMBOLS = "0123456789abcdefghijklmnopqrstuvwxyz";

    private SiteMapRenderer() {}

    public static String render(
            SelectionBox innerBox,
            TerrainSnapshot terrain,
            @Nullable WorldReference world,
            LayeredVoxelStore store,
            JsonObject args
    ) {
        int sx = innerBox.sizeX();
        int sz = innerBox.sizeZ();
        int x1 = clamp(McpJson.optInt(args, "min_x", 0), 0, sx - 1);
        int x2 = clamp(McpJson.optInt(args, "max_x", sx - 1), x1, sx - 1);
        int z1 = clamp(McpJson.optInt(args, "min_z", 0), 0, sz - 1);
        int z2 = clamp(McpJson.optInt(args, "max_z", sz - 1), z1, sz - 1);
        int span = Math.max(x2 - x1 + 1, z2 - z1 + 1);
        int defaultStep = Math.max(1, (int) Math.ceil(span / 41.0));
        int stride = clamp(McpJson.optInt(args, "step", defaultStep), 1, Math.max(1, span));
        boolean includeElevation = McpJson.optBool(args, "include_elevation", true);

        Map<String, LayeredVoxelStore.ModuleLayer> layers = store.getAcceptedLayersSnapshot();
        Map<String, Character> stepChars = new LinkedHashMap<>();
        Map<Long, Character> topStepAtXZ = new HashMap<>();
        int symIdx = 0;
        for (LayeredVoxelStore.ModuleLayer layer : layers.values()) {
            char ch = symIdx < STEP_SYMBOLS.length() ? STEP_SYMBOLS.charAt(symIdx) : '#';
            symIdx++;
            stepChars.put(layer.moduleId(), ch);
            for (Map.Entry<BlockPos, TaggedVoxel> e : layer.voxels().entrySet()) {
                BlockPos p = e.getKey();
                if (p.getX() < x1 || p.getX() > x2 || p.getZ() < z1 || p.getZ() > z2) continue;
                long key = colKey(p.getX(), p.getZ());
                if (e.getValue() != null && e.getValue().shape() != BlockShape.AIR) {
                    topStepAtXZ.put(key, ch);
                }
            }
        }

        List<Integer> xs = new ArrayList<>();
        for (int x = x1; x <= x2; x += stride) xs.add(x);
        List<Integer> zs = new ArrayList<>();
        for (int z = z1; z <= z2; z += stride) zs.add(z);

        int minG = Integer.MAX_VALUE;
        int maxG = Integer.MIN_VALUE;
        int[][] heights = new int[zs.size()][xs.size()];
        for (int zi = 0; zi < zs.size(); zi++) {
            int z = zs.get(zi);
            for (int xi = 0; xi < xs.size(); xi++) {
                int x = xs.get(xi);
                int g = terrain.originalGroundY(x, z);
                heights[zi][xi] = g;
                if (g != TerrainSnapshot.NO_KNOWN_SUPPORT) {
                    if (g < minG) minG = g;
                    if (g > maxG) maxG = g;
                }
            }
        }
        if (minG == Integer.MAX_VALUE) {
            minG = 0;
            maxG = 0;
        }

        StringBuilder sb = new StringBuilder();
        sb.append("=== SITE MAP (local X=").append(x1).append("..").append(x2)
                .append(", Z=").append(z1).append("..").append(z2)
                .append(", stride=").append(stride)
                .append(", size=").append(sx).append('x').append(innerBox.sizeY()).append('x').append(sz)
                .append(", groundY=").append(minG).append("..").append(maxG)
                .append(") ===\n");
        sb.append("Legend: H=orig_house R=orig_road F=farm T=tree ~=water .=open\n");
        if (!layers.isEmpty()) {
            sb.append("Steps (bottom -> top):\n");
            for (LayeredVoxelStore.ModuleLayer layer : layers.values()) {
                MasterPlan.ModuleBounds b = LayeredVoxelStore.computeLayerBounds(layer.voxels());
                sb.append("  ").append(stepChars.get(layer.moduleId())).append('=')
                        .append(layer.moduleId()).append(' ').append(b.toShortString())
                        .append(" (").append(layer.voxels().size()).append(" blocks)\n");
            }
        }

        sb.append("\n[FEATURE MAP]\n");
        appendXRuler(sb, xs);
        for (int zi = 0; zi < zs.size(); zi++) {
            int z = zs.get(zi);
            sb.append(String.format("%3d ", z));
            for (int xi = 0; xi < xs.size(); xi++) {
                int x = xs.get(xi);
                Character stepCh = topStepAtXZ.get(colKey(x, z));
                if (stepCh != null) {
                    sb.append(stepCh);
                } else if (terrain.isWater(x, z)) {
                    sb.append('~');
                } else {
                    sb.append(classifyWorldCell(world, x, z, heights[zi][xi], innerBox.sizeY()));
                }
            }
            sb.append('\n');
        }

        if (includeElevation) {
            sb.append("\n[ELEVATION MAP relative to minY=").append(minG)
                    .append(" (0..9,a..z; ?=unknown)]\n");
            appendXRuler(sb, xs);
            for (int zi = 0; zi < zs.size(); zi++) {
                int z = zs.get(zi);
                sb.append(String.format("%3d ", z));
                for (int xi = 0; xi < xs.size(); xi++) {
                    int g = heights[zi][xi];
                    if (g == TerrainSnapshot.NO_KNOWN_SUPPORT) {
                        sb.append('?');
                    } else {
                        int rel = clamp(g - minG, 0, ELEV_SYMBOLS.length() - 1);
                        sb.append(ELEV_SYMBOLS.charAt(rel));
                    }
                }
                sb.append('\n');
            }
        }

        Map<String, MasterPlan.AnchorSpec> anchors = store.getAcceptedAnchorsSnapshot();
        if (!anchors.isEmpty()) {
            sb.append("\nAnchors (").append(anchors.size()).append("):\n");
            for (MasterPlan.AnchorSpec a : anchors.values()) {
                sb.append("  ").append(a.name()).append(" (")
                        .append(a.x()).append(',').append(a.y()).append(',').append(a.z())
                        .append(' ').append(a.facing()).append(" role=").append(a.role()).append(")\n");
            }
        }
        return sb.toString().trim();
    }

    private static char classifyWorldCell(@Nullable WorldReference world, int x, int z, int g, int sizeY) {
        if (world == null || g == TerrainSnapshot.NO_KNOWN_SUPPORT) return '.';
        BlockState ground = world.at(x, g, z);
        if (ground != null && !ground.isAir()) {
            String gid = BuiltInRegistries.BLOCK.getKey(ground.getBlock()).getPath().toLowerCase(Locale.ROOT);
            if (gid.equals("dirt_path") || gid.equals("grass_path")) return 'R';
            if (gid.equals("farmland")) return 'F';
        }
        boolean foundTree = false;
        boolean foundFarm = false;
        for (int dy = 0; dy <= 5; dy++) {
            int y = g + dy;
            if (y < 0 || y >= sizeY) break;
            BlockState s = world.at(x, y, z);
            if (s == null || s.isAir()) continue;
            String id = BuiltInRegistries.BLOCK.getKey(s.getBlock()).getPath().toLowerCase(Locale.ROOT);
            if (isOrigBuildingBlock(id)) return 'H';
            if (id.contains("_log") || id.endsWith("_stem")) foundTree = true;
            if (id.contains("wheat") || id.contains("carrot") || id.contains("potato")
                    || id.contains("beetroot") || id.equals("farmland") || id.equals("hay_block")
                    || id.equals("composter")) {
                foundFarm = true;
            }
        }
        if (foundTree) return 'T';
        if (foundFarm) return 'F';
        return '.';
    }

    private static boolean isOrigBuildingBlock(String path) {
        return path.contains("planks") || path.contains("cobblestone") || path.contains("stairs")
                || path.contains("glass") || path.contains("door") || path.contains("bed")
                || path.contains("terracotta") || path.contains("bricks") || path.equals("bell");
    }

    private static void appendXRuler(StringBuilder sb, List<Integer> xs) {
        sb.append("    ");
        for (int i = 0; i < xs.size(); i++) {
            int x = xs.get(i);
            sb.append(i % 5 == 0 ? (char) ('0' + (x / 10) % 10) : ' ');
        }
        sb.append('\n');
        sb.append("    ");
        for (int i = 0; i < xs.size(); i++) {
            int x = xs.get(i);
            sb.append((char) ('0' + (x % 10)));
        }
        sb.append('\n');
    }

    private static long colKey(int x, int z) {
        return (((long) x) << 32) | (z & 0xFFFFFFFFL);
    }

    private static int clamp(int v, int lo, int hi) {
        return v < lo ? lo : (v > hi ? hi : v);
    }
}
