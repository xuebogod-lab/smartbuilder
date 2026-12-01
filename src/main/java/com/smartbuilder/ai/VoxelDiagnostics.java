package com.smartbuilder.ai;

import com.smartbuilder.ai.VoxelScriptEngine.BlockShape;
import com.smartbuilder.ai.VoxelScriptEngine.ScriptResult;
import com.smartbuilder.ai.VoxelScriptEngine.TaggedVoxel;
import com.smartbuilder.data.SelectionBox;
import net.minecraft.core.BlockPos;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.Set;

/**
 * Automated local voxel inspector for the Master Architect Agent.
 * Inspired by Minecraft walkability benchmarks (step-up <= 1, drop-down <= 3, headroom >= 2)
 * and automated structural/floating/lighting validation.
 */
public final class VoxelDiagnostics {

    public record Report(
            int solidVoxels,
            int uniqueTags,
            int minY,
            int maxY,
            int outOfBoundsCount,
            int floatingVoxels,
            int walkableTiles,
            int maxWalkableY,
            int lightSources,
            List<String> issues
    ) {
        public boolean hasMajorIssues() {
            return !issues.isEmpty();
        }

        public String toChineseHudSummary() {
            return String.format("体检结果：实体 %d 格 | %d 种部位 | 高度 %d~%d | 步行可达 %d 格(最高Y=%d) | 光源 %d | 悬空 %d",
                    solidVoxels, uniqueTags, minY, maxY, walkableTiles, maxWalkableY, lightSources, floatingVoxels);
        }

        public String toAgentPromptReport() {
            StringBuilder sb = new StringBuilder();
            sb.append("LOCAL VOXEL DIAGNOSTICS REPORT:\n");
            sb.append("- Solid voxels placed: ").append(solidVoxels).append("\n");
            sb.append("- Architectural part tags used: ").append(uniqueTags).append("\n");
            sb.append("- Vertical span (local Y): ").append(minY).append(" to ").append(maxY).append("\n");
            sb.append("- Out-of-bounds dropped: ").append(outOfBoundsCount).append("\n");
            sb.append("- Disconnected floating structural blocks: ").append(floatingVoxels).append("\n");
            sb.append("- Minecraft-rule walkable area (step up<=1, drop<=3, headroom>=2): ")
                    .append(walkableTiles).append(" tiles (max walkable Y=").append(maxWalkableY).append(")\n");
            sb.append("- Light sources (lantern/torch/glow/campfire): ").append(lightSources).append("\n");
            if (issues.isEmpty()) {
                sb.append("- Detected structural issues: NONE (looks structurally sound; focus polish on richer architectural silhouette, layered roofs, weathering scatter, foliage, and warm night lighting).\n");
            } else {
                sb.append("- DETECTED ISSUES TO FIX:\n");
                for (String issue : issues) {
                    sb.append("  * ").append(issue).append("\n");
                }
            }
            return sb.toString();
        }
    }

    private VoxelDiagnostics() {}

    public static Report analyze(ScriptResult result, SelectionBox innerBox) {
        Map<BlockPos, TaggedVoxel> voxels = result.voxels();
        int solidCount = 0;
        int minY = Integer.MAX_VALUE;
        int maxY = Integer.MIN_VALUE;
        int lightSources = 0;

        Set<BlockPos> structuralSolids = new HashSet<>();
        Set<BlockPos> allSolids = new HashSet<>();

        for (Map.Entry<BlockPos, TaggedVoxel> e : voxels.entrySet()) {
            TaggedVoxel tv = e.getValue();
            if (tv.shape() == BlockShape.AIR) continue;
            BlockPos p = e.getKey();
            solidCount++;
            minY = Math.min(minY, p.getY());
            maxY = Math.max(maxY, p.getY());

            if (tv.shape() == BlockShape.LANTERN || tv.shape() == BlockShape.TORCH
                    || tv.shape() == BlockShape.GLOW
                    || tv.partTag().contains("campfire")) {
                lightSources++;
            }

            if (isStandableSolid(tv.shape())) {
                allSolids.add(p);
            }
            if (isStructural(tv.shape())) {
                structuralSolids.add(p);
            }
        }

        if (solidCount == 0) {
            minY = 0;
            maxY = 0;
        }

        // 1. Floating structural block check (6-connected BFS from grounded bottom band)
        int floating = countFloating(structuralSolids, minY);

        // 2. Minecraft-rule walkability BFS (step up <= 1, drop <= 3, headroom >= 2)
        int[] walkStats = computeWalkability(allSolids, voxels, innerBox, minY);
        int walkableTiles = walkStats[0];
        int maxWalkableY = walkStats[1];

        // 3. Heuristic quality issues
        List<String> issues = new ArrayList<>();
        if (solidCount < 60) {
            issues.add("Structure is very sparse (" + solidCount + " blocks). Expand architectural massing, roofs, terraces, and details.");
        }
        if (result.outOfBoundsCount() > Math.max(40, solidCount / 5)) {
            issues.add("Too many out-of-bounds blocks dropped (" + result.outOfBoundsCount() + "). Keep all coordinates strictly within [0, SX-1], [0, SY-1], [0, SZ-1].");
        }
        if (floating > Math.max(25, solidCount / 15)) {
            issues.add("Found " + floating + " disconnected floating structural blocks. Connect all roofs/balconies/bridges with pillars, brackets, arches, or pillarDown().");
        }
        if (result.usedTags().size() < 6) {
            issues.add("Only " + result.usedTags().size() + " architectural part tags used. Enrich visual hierarchy with distinct foundation, wall, weathered_stone, frame, roof, roof_trim, stair, foliage, and glow/light tags.");
        }
        if (solidCount > 250 && lightSources < Math.max(4, solidCount / 400)) {
            issues.add("Very few light sources (" + lightSources + "). Add hanging lanterns, glow accents, or torches along paths, eaves, and interiors so night/shadow areas are illuminated.");
        }
        if (solidCount > 400 && (maxY - minY) >= 10 && walkableTiles < 12) {
            issues.add("Very low Minecraft walkable area (" + walkableTiles + " tiles). Ensure doorways have 2-block headroom and floors/terraces are connected by stairsLine() or spiralStair().");
        }

        return new Report(
                solidCount,
                result.usedTags().size(),
                minY,
                maxY,
                result.outOfBoundsCount(),
                floating,
                walkableTiles,
                maxWalkableY,
                lightSources,
                issues
        );
    }

    private static boolean isStructural(BlockShape s) {
        return s != BlockShape.AIR && s != BlockShape.WATER && s != BlockShape.LEAVES
                && s != BlockShape.LANTERN && s != BlockShape.TORCH && s != BlockShape.CHAIN
                && s != BlockShape.CARPET && s != BlockShape.FLOWER_POT;
    }

    private static boolean isStandableSolid(BlockShape s) {
        return s == BlockShape.BLOCK || s == BlockShape.PILLAR || s == BlockShape.STAIRS
                || s == BlockShape.SLAB || s == BlockShape.GLASS || s == BlockShape.GLOW;
    }

    private static int countFloating(Set<BlockPos> solids, int minY) {
        if (solids.isEmpty()) return 0;
        Set<BlockPos> grounded = new HashSet<>();
        Queue<BlockPos> q = new ArrayDeque<>();
        int groundBand = minY + 2;
        for (BlockPos p : solids) {
            if (p.getY() <= groundBand) {
                grounded.add(p);
                q.add(p);
            }
        }
        int[][] dirs = {{1,0,0},{-1,0,0},{0,1,0},{0,-1,0},{0,0,1},{0,0,-1}};
        while (!q.isEmpty()) {
            BlockPos cur = q.poll();
            for (int[] d : dirs) {
                BlockPos nb = cur.offset(d[0], d[1], d[2]);
                if (solids.contains(nb) && grounded.add(nb)) {
                    q.add(nb);
                }
            }
        }
        return solids.size() - grounded.size();
    }

    private static int[] computeWalkability(Set<BlockPos> standable, Map<BlockPos, TaggedVoxel> voxels,
                                            SelectionBox innerBox, int minY) {
        if (standable.isEmpty()) return new int[]{0, 0};

        // Precompute valid standing floor positions (solid block with 2-block clear headroom above)
        Set<BlockPos> validFloors = new HashSet<>();
        for (BlockPos p : standable) {
            if (hasHeadroom(p, voxels)) {
                validFloors.add(p);
            }
        }
        if (validFloors.isEmpty()) return new int[]{0, 0};

        // Seed from lowest walkable band (within 3 blocks of lowest valid floor)
        int lowestWalkY = Integer.MAX_VALUE;
        for (BlockPos p : validFloors) {
            if (p.getY() < lowestWalkY) lowestWalkY = p.getY();
        }

        Set<BlockPos> visited = new HashSet<>();
        Queue<BlockPos> q = new ArrayDeque<>();
        int maxWalkY = lowestWalkY;

        for (BlockPos p : validFloors) {
            if (p.getY() <= lowestWalkY + 2) {
                visited.add(p);
                q.add(p);
            }
        }

        int[][] horiz = {{1,0},{-1,0},{0,1},{0,-1}};
        while (!q.isEmpty()) {
            BlockPos cur = q.poll();
            if (cur.getY() > maxWalkY) maxWalkY = cur.getY();
            for (int[] h : horiz) {
                int nx = cur.getX() + h[0];
                int nz = cur.getZ() + h[1];
                if (nx < 0 || nx >= innerBox.sizeX() || nz < 0 || nz >= innerBox.sizeZ()) continue;
                // Minecraft rule: step up <= 1, drop down <= 3
                for (int dy = 1; dy >= -3; dy--) {
                    int ny = cur.getY() + dy;
                    BlockPos cand = new BlockPos(nx, ny, nz);
                    if (validFloors.contains(cand)) {
                        if (visited.add(cand)) {
                            q.add(cand);
                        }
                        break; // Land on highest valid floor at (nx, nz) within reach
                    }
                }
            }
        }
        return new int[]{visited.size(), maxWalkY};
    }

    private static boolean hasHeadroom(BlockPos floor, Map<BlockPos, TaggedVoxel> voxels) {
        for (int dy = 1; dy <= 2; dy++) {
            TaggedVoxel above = voxels.get(floor.above(dy));
            if (above != null && above.shape() != BlockShape.AIR
                    && above.shape() != BlockShape.TORCH
                    && above.shape() != BlockShape.CARPET
                    && above.shape() != BlockShape.DOOR
                    && above.shape() != BlockShape.LANTERN) {
                return false;
            }
        }
        return true;
    }
}
