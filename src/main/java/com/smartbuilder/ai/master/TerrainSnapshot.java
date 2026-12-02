package com.smartbuilder.ai.master;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.smartbuilder.ai.WorldContextExtractor;
import com.smartbuilder.data.SelectionBox;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.tags.FluidTags;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;

/**
 * Immutable local snapshot of the original site terrain (Section 2 of Master Architect Spec).
 * Captured once on the game thread so background Rhino execution and geometry validation
 * never access Minecraft Level off-thread, while retaining exact per-column original ground,
 * water, surface type, reserved areas, and unknown-support flags.
 */
public final class TerrainSnapshot {

    public static final int NO_KNOWN_SUPPORT = Integer.MIN_VALUE;

    public enum SurfaceKind {
        GRASS,
        ROAD,
        STONE,
        WATER,
        UNKNOWN
    }

    private final SelectionBox innerBox;
    private final boolean soloMode;
    private final int sizeX;
    private final int sizeY;
    private final int sizeZ;
    private final int[][] originalGroundY; // local Y in [0, SY-1] or NO_KNOWN_SUPPORT
    private final int[][] waterSurfaceY;   // local Y or NO_KNOWN_SUPPORT
    private final SurfaceKind[][] surfaceKind;
    private final boolean[][] reserved;

    public TerrainSnapshot(
            SelectionBox innerBox,
            boolean soloMode,
            int[][] originalGroundY,
            int[][] waterSurfaceY,
            SurfaceKind[][] surfaceKind,
            boolean[][] reserved
    ) {
        this.innerBox = innerBox;
        this.soloMode = soloMode;
        this.sizeX = innerBox.sizeX();
        this.sizeY = innerBox.sizeY();
        this.sizeZ = innerBox.sizeZ();
        this.originalGroundY = originalGroundY;
        this.waterSurfaceY = waterSurfaceY;
        this.surfaceKind = surfaceKind;
        this.reserved = reserved;
    }

    /**
     * Captures a live snapshot from the Minecraft world (must be invoked on client/server thread).
     */
    public static TerrainSnapshot capture(@Nullable Level level, SelectionBox innerBox, boolean soloMode) {
        int sx = innerBox.sizeX();
        int sz = innerBox.sizeZ();
        int[][] ground = new int[sx][sz];
        int[][] water = new int[sx][sz];
        SurfaceKind[][] kinds = new SurfaceKind[sx][sz];
        boolean[][] res = new boolean[sx][sz];

        if (soloMode || level == null) {
            for (int x = 0; x < sx; x++) {
                Arrays.fill(ground[x], 0);
                Arrays.fill(water[x], NO_KNOWN_SUPPORT);
                Arrays.fill(kinds[x], SurfaceKind.GRASS);
            }
            return new TerrainSnapshot(innerBox, true, ground, water, kinds, res);
        }

        int scanMinWy = innerBox.min().getY() - 8;
        int scanMaxWy = innerBox.max().getY();

        for (int lx = 0; lx < sx; lx++) {
            int wx = innerBox.min().getX() + lx;
            for (int lz = 0; lz < sz; lz++) {
                int wz = innerBox.min().getZ() + lz;
                int gWy = WorldContextExtractor.findSolidGroundWorldY(level, wx, wz, scanMinWy, scanMaxWy);
                if (gWy < scanMinWy) {
                    ground[lx][lz] = NO_KNOWN_SUPPORT;
                } else {
                    ground[lx][lz] = gWy - innerBox.min().getY();
                }

                int waterLocalY = NO_KNOWN_SUPPORT;
                for (int wy = scanMaxWy; wy >= Math.max(innerBox.min().getY(), gWy + 1); wy--) {
                    BlockState s = level.getBlockState(new BlockPos(wx, wy, wz));
                    if (s.getFluidState().is(FluidTags.WATER)) {
                        waterLocalY = wy - innerBox.min().getY();
                        break;
                    }
                }
                water[lx][lz] = waterLocalY;

                if (waterLocalY != NO_KNOWN_SUPPORT) {
                    kinds[lx][lz] = SurfaceKind.WATER;
                } else if (gWy < scanMinWy) {
                    kinds[lx][lz] = SurfaceKind.UNKNOWN;
                } else {
                    BlockState gs = level.getBlockState(new BlockPos(wx, gWy, wz));
                    String path = BuiltInRegistries.BLOCK.getKey(gs.getBlock()).getPath();
                    if (path.contains("path") || path.contains("cobble") || path.contains("brick") || path.contains("plank")) {
                        kinds[lx][lz] = SurfaceKind.ROAD;
                    } else if (path.contains("stone") || path.contains("deepslate") || path.contains("gravel")) {
                        kinds[lx][lz] = SurfaceKind.STONE;
                    } else {
                        kinds[lx][lz] = SurfaceKind.GRASS;
                    }
                }
            }
        }
        return new TerrainSnapshot(innerBox, false, ground, water, kinds, res);
    }

    /**
     * Helper factory for deterministic unit tests (flat ground or synthetic slope).
     */
    public static TerrainSnapshot synthetic(int sx, int sy, int sz, java.util.function.IntBinaryOperator heightFn) {
        SelectionBox box = new SelectionBox(BlockPos.ZERO, new BlockPos(sx - 1, sy - 1, sz - 1));
        int[][] ground = new int[sx][sz];
        int[][] water = new int[sx][sz];
        SurfaceKind[][] kinds = new SurfaceKind[sx][sz];
        boolean[][] res = new boolean[sx][sz];
        for (int x = 0; x < sx; x++) {
            for (int z = 0; z < sz; z++) {
                int h = heightFn.applyAsInt(x, z);
                ground[x][z] = h;
                water[x][z] = NO_KNOWN_SUPPORT;
                kinds[x][z] = (h == NO_KNOWN_SUPPORT) ? SurfaceKind.UNKNOWN : SurfaceKind.GRASS;
            }
        }
        return new TerrainSnapshot(box, false, ground, water, kinds, res);
    }

    public SelectionBox innerBox() { return innerBox; }
    public boolean isSoloMode() { return soloMode; }
    public int sizeX() { return sizeX; }
    public int sizeY() { return sizeY; }
    public int sizeZ() { return sizeZ; }

    public boolean inXZ(int lx, int lz) {
        return lx >= 0 && lx < sizeX && lz >= 0 && lz < sizeZ;
    }

    public int originalGroundY(int lx, int lz) {
        if (!inXZ(lx, lz)) return NO_KNOWN_SUPPORT;
        return originalGroundY[lx][lz];
    }

    public boolean hasKnownSupport(int lx, int lz) {
        return originalGroundY(lx, lz) != NO_KNOWN_SUPPORT;
    }

    public boolean isWater(int lx, int lz) {
        return inXZ(lx, lz) && waterSurfaceY[lx][lz] != NO_KNOWN_SUPPORT;
    }

    public int waterSurfaceY(int lx, int lz) {
        return inXZ(lx, lz) ? waterSurfaceY[lx][lz] : NO_KNOWN_SUPPORT;
    }

    public SurfaceKind surfaceKind(int lx, int lz) {
        return inXZ(lx, lz) ? surfaceKind[lx][lz] : SurfaceKind.UNKNOWN;
    }

    public boolean isReserved(int lx, int lz) {
        return inXZ(lx, lz) && reserved[lx][lz];
    }

    public void markReserved(int lx, int lz) {
        if (inXZ(lx, lz)) reserved[lx][lz] = true;
    }

    public record Footprint(int minX, int minZ, int maxX, int maxZ, RegionStats terrain) {}

    /** Shortlist dry, gently sloping footprints without running a placement search in Rhino. */
    public List<Footprint> suggestFootprints(int minX, int minZ, int maxX, int maxZ, int width, int depth) {
        int lastX = maxX - width + 1;
        int lastZ = maxZ - depth + 1;
        int stepX = Math.max(1, (lastX - minX + 30) / 31);
        int stepZ = Math.max(1, (lastZ - minZ + 30) / 31);
        record Candidate(int x, int z, int score) {}
        if (width < 1 || depth < 1 || lastX < minX || lastZ < minZ) return List.of();
        int[] xOffsets = sampleOffsets(width);
        int[] zOffsets = sampleOffsets(depth);
        List<Candidate> candidates = new ArrayList<>();
        for (int z = minZ; ; z = Math.min(lastZ, z + stepZ)) {
            for (int x = minX; ; x = Math.min(lastX, x + stepX)) {
                int low = Integer.MAX_VALUE;
                int high = Integer.MIN_VALUE;
                int unsuitable = 0;
                for (int dz : zOffsets) {
                    for (int dx : xOffsets) {
                        int y = originalGroundY(x + dx, z + dz);
                        if (y == NO_KNOWN_SUPPORT || isWater(x + dx, z + dz) || isReserved(x + dx, z + dz)
                                || surfaceKind(x + dx, z + dz) == SurfaceKind.ROAD) {
                            unsuitable++;
                        } else {
                            low = Math.min(low, y);
                            high = Math.max(high, y);
                        }
                    }
                }
                if (low <= high) candidates.add(new Candidate(x, z, high - low + 16 * unsuitable));
                if (x == lastX) break;
            }
            if (z == lastZ) break;
        }
        candidates.sort(Comparator.comparingInt(Candidate::score));
        List<Footprint> footprints = new ArrayList<>();
        for (Candidate candidate : candidates.stream().limit(12).toList()) {
            int x = candidate.x(), z = candidate.z();
            if (footprints.stream().anyMatch(f -> Math.abs(f.minX() - x) < Math.max(1, width / 2)
                    && Math.abs(f.minZ() - z) < Math.max(1, depth / 2))) continue;
            var stats = analyzeRegion(x, z, x + width - 1, z + depth - 1);
            if (stats.waterColumns() + stats.unsupportedColumns() >= stats.totalColumns()) continue;
            footprints.add(new Footprint(x, z, x + width - 1, z + depth - 1, stats));
            if (footprints.size() == 3) break;
        }
        return footprints;
    }

    private static int[] sampleOffsets(int size) {
        int count = Math.min(size, 6);
        int[] offsets = new int[count];
        for (int i = 0; i < count; i++) offsets[i] = i * (size - 1) / Math.max(1, count - 1);
        return offsets;
    }

    public record RegionStats(
            int minGroundY,
            int medianGroundY,
            int maxGroundY,
            int slopeSpan,
            String slopeDirection,
            int waterColumns,
            int unsupportedColumns,
            int roadColumns,
            int totalColumns
    ) {}

    public RegionStats analyzeRegion(int x1, int z1, int x2, int z2) {
        int minX = Math.max(0, Math.min(x1, x2));
        int maxX = Math.min(sizeX - 1, Math.max(x1, x2));
        int minZ = Math.max(0, Math.min(z1, z2));
        int maxZ = Math.min(sizeZ - 1, Math.max(z1, z2));

        List<Integer> heights = new ArrayList<>();
        int waterCols = 0, unsupportedCols = 0, roadCols = 0, total = 0;
        double nSum = 0, sSum = 0, wSum = 0, eSum = 0;
        int nCnt = 0, sCnt = 0, wCnt = 0, eCnt = 0;

        for (int x = minX; x <= maxX; x++) {
            for (int z = minZ; z <= maxZ; z++) {
                total++;
                if (isWater(x, z)) waterCols++;
                if (surfaceKind[x][z] == SurfaceKind.ROAD) roadCols++;
                int g = originalGroundY[x][z];
                if (g == NO_KNOWN_SUPPORT) {
                    unsupportedCols++;
                } else {
                    heights.add(g);
                    if (z == minZ) { nSum += g; nCnt++; }
                    if (z == maxZ) { sSum += g; sCnt++; }
                    if (x == minX) { wSum += g; wCnt++; }
                    if (x == maxX) { eSum += g; eCnt++; }
                }
            }
        }

        if (heights.isEmpty()) {
            return new RegionStats(0, 0, 0, 0, "flat", waterCols, unsupportedCols, roadCols, total);
        }
        Collections.sort(heights);
        int minY = heights.get(0);
        int maxY = heights.get(heights.size() - 1);
        int medY = heights.get(heights.size() / 2);

        String slopeDir = "flat";
        double dxSlope = (eCnt > 0 && wCnt > 0) ? (eSum / eCnt - wSum / wCnt) : 0;
        double dzSlope = (sCnt > 0 && nCnt > 0) ? (sSum / sCnt - nSum / nCnt) : 0;
        if (Math.max(Math.abs(dxSlope), Math.abs(dzSlope)) >= 1.5) {
            if (Math.abs(dxSlope) >= Math.abs(dzSlope)) {
                slopeDir = dxSlope > 0 ? "rises_toward_east(+X)" : "rises_toward_west(-X)";
            } else {
                slopeDir = dzSlope > 0 ? "rises_toward_south(+Z)" : "rises_toward_north(-Z)";
            }
        }
        return new RegionStats(minY, medY, maxY, maxY - minY, slopeDir, waterCols, unsupportedCols, roadCols, total);
    }

    /**
     * Compact JSON terrain summary for Chief Architect or a single module's bounds + perimeter.
     */
    public String summarizeRegionJson(int x1, int z1, int x2, int z2, int gridSamples) {
        RegionStats st = analyzeRegion(x1, z1, x2, z2);
        JsonObject obj = new JsonObject();
        obj.addProperty("solo_mode", soloMode);
        obj.addProperty("region_x", x1 + ".." + x2);
        obj.addProperty("region_z", z1 + ".." + z2);
        obj.addProperty("ground_min_y", st.minGroundY());
        obj.addProperty("ground_median_y", st.medianGroundY());
        obj.addProperty("ground_max_y", st.maxGroundY());
        obj.addProperty("slope_span", st.slopeSpan());
        obj.addProperty("slope_direction", st.slopeDirection());
        obj.addProperty("water_columns", st.waterColumns());
        obj.addProperty("unsupported_columns", st.unsupportedColumns());
        obj.addProperty("road_columns", st.roadColumns());

        int minX = Math.max(0, Math.min(x1, x2));
        int maxX = Math.min(sizeX - 1, Math.max(x1, x2));
        int minZ = Math.max(0, Math.min(z1, z2));
        int maxZ = Math.min(sizeZ - 1, Math.max(z1, z2));
        int cols = Math.max(1, Math.min(gridSamples, maxX - minX + 1));
        int rows = Math.max(1, Math.min(gridSamples, maxZ - minZ + 1));

        JsonArray xsArr = new JsonArray();
        for (int c = 0; c < cols; c++) {
            int x = minX + (cols == 1 ? 0 : (c * (maxX - minX)) / (cols - 1));
            xsArr.add(x);
        }
        JsonArray zsArr = new JsonArray();
        for (int r = 0; r < rows; r++) {
            int z = minZ + (rows == 1 ? 0 : (r * (maxZ - minZ)) / (rows - 1));
            zsArr.add(z);
        }
        obj.add("sampled_x", xsArr);
        obj.add("sampled_z", zsArr);

        JsonArray grid = new JsonArray();
        JsonArray waterGrid = new JsonArray();
        for (int r = 0; r < rows; r++) {
            int z = zsArr.get(r).getAsInt();
            JsonArray rowArr = new JsonArray();
            JsonArray waterRow = new JsonArray();
            for (int c = 0; c < cols; c++) {
                int x = xsArr.get(c).getAsInt();
                int g = originalGroundY(x, z);
                rowArr.add(g == NO_KNOWN_SUPPORT ? -999 : g);
                waterRow.add(isWater(x, z) ? 1 : 0);
            }
            grid.add(rowArr);
            waterGrid.add(waterRow);
        }
        obj.add("sampled_ground_y_grid", grid);
        if (st.waterColumns() > 0) {
            obj.add("sampled_water_grid", waterGrid);
        }
        return obj.toString();
    }
}
