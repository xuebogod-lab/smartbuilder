package com.smartbuilder.ai.master;

import com.smartbuilder.ai.VoxelScriptEngine.BlockShape;
import com.smartbuilder.ai.VoxelScriptEngine.TaggedVoxel;
import com.smartbuilder.data.SelectionBox;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Queue;
import java.util.Set;

/**
 * Deterministic, coordinate-exact geometry & terrain-fit validator (Sections 2 & 3 of Master Architect Spec).
 *
 * Checks every candidate module layer against the immutable original TerrainSnapshot and accepted upstream layers:
 * 1. Inner-box & module write-bounds enforcement (flags unauthorized overwrites with exact coords).
 * 2. Grounding / floating support check (supports flat_grounded, sloped_terraced, stilts_or_bridge, floating_special).
 * 3. Perimeter exposed retaining wall height & contiguous run check (rejects ungrounded giant pedestals & tall flat retaining cliffs).
 * 4. Column-by-column cut & fill thickness check (catches thick fill soil rings used to hide tall walls).
 * 5. Doorway/anchor headroom & Minecraft-rule walkability BFS (step up <= 1, drop <= 3, headroom >= 2).
 * 6. Measured realized anchor extraction (snaps anchors to actual generated top surface Y for downstream propagation).
 */
public final class ModuleGeometryValidator {

    public record GeometryIssue(
            String code,
            String message,
            BlockPos samplePos
    ) {}

    public record ValidationReport(
            boolean passed,
            int solidVoxels,
            int floatingVoxels,
            int maxExposedWallHeight,
            int maxExposedWallRun,
            int maxFillThickness,
            int maxCutDepth,
            int walkableTiles,
            Map<String, MasterPlan.AnchorSpec> measuredAnchors,
            List<GeometryIssue> issues,
            String errorSignature
    ) {
        public String toChineseHudSummary(String moduleId) {
            return String.format("[%s] 几何%s | 实体 %d | 悬空 %d | 外露基座高 %d(连长 %d) | 填土厚 %d | 可步 %d",
                    moduleId, passed ? "通过" : "失败(" + issues.size() + "项)",
                    solidVoxels, floatingVoxels, maxExposedWallHeight, maxExposedWallRun, maxFillThickness, walkableTiles);
        }

        public String toRepairPrompt(MasterPlan.ModuleSpec step) {
            return toGeometryReport(step, "");
        }

        public String toGeometryReport(MasterPlan.ModuleSpec mod, String conflict) {
            boolean valid = passed && conflict.isEmpty();
            StringBuilder sb = new StringBuilder();
            sb.append("LOCAL GEOMETRY & TERRAIN VALIDATION ").append(valid ? "PASSED" : "FAILED")
                    .append(" FOR STEP '").append(mod.id()).append("':\n");
            sb.append("- Realized extent: ").append(mod.bounds().toShortString()).append("\n");
            sb.append("- Terrain constraints: mode=").append(mod.terrainConstraint().supportMode())
                    .append(", maxExposedWallHeight=").append(mod.terrainConstraint().maxExposedWallHeight())
                    .append(", maxExposedWallRun=").append(mod.terrainConstraint().maxExposedWallRun())
                    .append(", maxFillThickness=").append(mod.terrainConstraint().maxFillThickness())
                    .append(", maxCutDepth=").append(mod.terrainConstraint().maxCutDepth()).append("\n");
            sb.append("- Measured stats: solidVoxels=").append(solidVoxels)
                    .append(", floatingVoxels=").append(floatingVoxels)
                    .append(", maxExposedWallHeight=").append(maxExposedWallHeight)
                    .append(", maxExposedWallRun=").append(maxExposedWallRun)
                    .append(", maxFillThickness=").append(maxFillThickness)
                    .append(", maxCutDepth=").append(maxCutDepth)
                    .append(", walkableTiles=").append(walkableTiles).append("\n");
            if (valid) return sb.toString();
            sb.append("- SPECIFIC ISSUES WITH COORDINATES:\n");
            if (!conflict.isEmpty()) sb.append("  * ").append(conflict).append("\n");
            for (GeometryIssue issue : issues) {
                sb.append("  * [").append(issue.code()).append("] ").append(issue.message());
                if (issue.samplePos() != null) {
                    sb.append(" @ (").append(issue.samplePos().getX()).append(",")
                            .append(issue.samplePos().getY()).append(",")
                            .append(issue.samplePos().getZ()).append(")");
                }
                sb.append("\n");
            }
            sb.append("Fix locally first: lower plinth/terrace, step along the slope, clear blocked doorways/headroom, or connect stairs directly to original ground/upstream anchors.\n");
            return sb.toString();
        }
    }

    private ModuleGeometryValidator() {}

    public static ValidationReport validate(
            MasterPlan.ModuleSpec module,
            RhinoModuleExecutor.ModuleExecResult exec,
            SelectionBox innerBox,
            LayeredVoxelStore.LayeredSiteView siteView
    ) {
        TerrainSnapshot terrain = siteView.terrain();
        MasterPlan.TerrainConstraint tc = module.terrainConstraint();
        Map<BlockPos, TaggedVoxel> voxels = exec.voxels();
        List<GeometryIssue> issues = new ArrayList<>();

        // 1. Check bounds & unauthorized writes
        int solidCount = 0;
        Set<BlockPos> structuralSolids = new HashSet<>();
        Map<Long, List<Integer>> solidYsByCol = new HashMap<>();

        for (Map.Entry<BlockPos, TaggedVoxel> e : voxels.entrySet()) {
            TaggedVoxel tv = e.getValue();
            if (tv.shape() == BlockShape.AIR) continue;
            solidCount++;
            BlockPos p = e.getKey();
            if (isStructural(tv.shape())) {
                structuralSolids.add(p);
                long colKey = colKey(p.getX(), p.getZ());
                solidYsByCol.computeIfAbsent(colKey, k -> new ArrayList<>()).add(p.getY());
            }
        }

        if (solidCount == 0) {
            issues.add(new GeometryIssue("EMPTY_MODULE", "Module script produced 0 solid blocks.", null));
        }
        if (exec.outOfInnerBoxCount() > 0) {
            BlockPos sample = exec.sampleOutOfBoundsCoords().isEmpty() ? null : exec.sampleOutOfBoundsCoords().get(0);
            issues.add(new GeometryIssue("OUT_OF_INNER_BOX",
                    exec.outOfInnerBoxCount() + " writes exceeded inner selection box.", sample));
        }
        if (exec.outOfModuleBoundsCount() > Math.max(4, solidCount / 20)) {
            BlockPos sample = exec.sampleOutOfBoundsCoords().isEmpty() ? null : exec.sampleOutOfBoundsCoords().get(0);
            issues.add(new GeometryIssue("UNAUTHORIZED_OVERWRITE",
                    exec.outOfModuleBoundsCount() + " writes exceeded allowed module bounds " + module.bounds().toShortString(), sample));
        }

        // 2. Grounding & Floating Support Check
        int floatingCount = 0;
        BlockPos sampleFloating = null;
        if (!tc.allowFloating() && !structuralSolids.isEmpty()) {
            Set<BlockPos> grounded = new HashSet<>();
            Queue<BlockPos> q = new ArrayDeque<>();
            for (BlockPos p : structuralSolids) {
                boolean touchesGround = false;
                if (terrain.isSoloMode() && p.getY() == 0) {
                    touchesGround = true;
                } else {
                    int origG = terrain.originalGroundY(p.getX(), p.getZ());
                    if (origG != TerrainSnapshot.NO_KNOWN_SUPPORT && p.getY() <= origG + 1) {
                        touchesGround = true;
                    }
                }
                if (!touchesGround && touchesUpstreamSolid(p, siteView.upstreamVoxels())) {
                    touchesGround = true;
                }
                if (touchesGround && grounded.add(p)) {
                    q.add(p);
                }
            }
            int[][] dirs6 = {{1,0,0},{-1,0,0},{0,1,0},{0,-1,0},{0,0,1},{0,0,-1}};
            while (!q.isEmpty()) {
                BlockPos cur = q.poll();
                for (int[] d : dirs6) {
                    BlockPos nb = cur.offset(d[0], d[1], d[2]);
                    if (structuralSolids.contains(nb) && grounded.add(nb)) {
                        q.add(nb);
                    }
                }
            }
            for (BlockPos p : structuralSolids) {
                if (!grounded.contains(p)) {
                    floatingCount++;
                    if (sampleFloating == null) sampleFloating = p;
                }
            }
            int floatLimit = Math.max(3, solidCount / 40);
            if (floatingCount > floatLimit || (grounded.isEmpty() && solidCount > 0)) {
                int origAtSample = sampleFloating != null ? terrain.originalGroundY(sampleFloating.getX(), sampleFloating.getZ()) : -1;
                issues.add(new GeometryIssue("FLOATING_STRUCTURE",
                        "Found " + floatingCount + " unsupported floating structural blocks (origGroundY="
                                + (origAtSample == TerrainSnapshot.NO_KNOWN_SUPPORT ? "NONE" : origAtSample)
                                + "). Root foundations onto known ground or accepted upstream supports.",
                        sampleFloating));
            }
        }

        // 3. Exposed Perimeter Retaining-Wall Height & Contiguous Run Check (only when not solo flat / floating_special / stilts)
        int maxExposedH = 0;
        int maxExposedRun = 0;
        BlockPos worstExposedPos = null;
        int worstOrigY = 0;
        int worstBaseY = 0;

        if (!tc.allowFloating() && !"stilts_or_bridge".equals(tc.supportMode()) && !solidYsByCol.isEmpty()) {
            // Compute solid-backed plinth top Y per column (distinguishes solid raised platforms from hollow house walls!)
            Map<Long, Integer> exposedHeightByCol = new HashMap<>();
            for (Map.Entry<Long, List<Integer>> colEntry : solidYsByCol.entrySet()) {
                int x = colX(colEntry.getKey());
                int z = colZ(colEntry.getKey());
                int origG = terrain.originalGroundY(x, z);
                if (origG == TerrainSnapshot.NO_KNOWN_SUPPORT) continue;

                // Test backing inward from the actual exposed face, so a hollow building shell does
                // not count as retained fill just because it has solid neighbors along its facade.
                List<Direction> exposedFaces = new ArrayList<>(4);
                for (Direction face : Direction.Plane.HORIZONTAL) {
                    if (!hasSolidAtOrAbove(x + face.getStepX(), z + face.getStepZ(), origG + 1,
                            structuralSolids, siteView.upstreamVoxels())) {
                        exposedFaces.add(face);
                    }
                }
                if (exposedFaces.isEmpty()) continue;

                int plinthTop = origG;
                for (int y = origG + 1; y < innerBox.sizeY(); y++) {
                    BlockPos pos = new BlockPos(x, y, z);
                    if (!structuralSolids.contains(pos)) break;
                    boolean backed = false;
                    for (Direction face : exposedFaces) {
                        if (hasRetainedFillBehind(pos, face.getOpposite(), structuralSolids, siteView.upstreamVoxels())) {
                            backed = true;
                            break;
                        }
                    }
                    if (!backed) break;
                    plinthTop = y;
                }
                int exposedH = plinthTop - origG;
                if (exposedH > 0) {
                    exposedHeightByCol.put(colEntry.getKey(), exposedH);
                    if (exposedH > maxExposedH) {
                        maxExposedH = exposedH;
                        worstExposedPos = new BlockPos(x, plinthTop, z);
                        worstOrigY = origG;
                        worstBaseY = plinthTop;
                    }
                }
            }

            // Compute longest contiguous chain of perimeter columns exceeding maxExposedWallHeight
            Set<Long> tallCols = new HashSet<>();
            for (Map.Entry<Long, Integer> e : exposedHeightByCol.entrySet()) {
                if (e.getValue() > tc.maxExposedWallHeight()) {
                    tallCols.add(e.getKey());
                }
            }
            Set<Long> visitedTall = new HashSet<>();
            for (long start : tallCols) {
                if (!visitedTall.add(start)) continue;
                int run = 0;
                Queue<Long> q = new ArrayDeque<>();
                q.add(start);
                while (!q.isEmpty()) {
                    long cur = q.poll();
                    run++;
                    int cx = colX(cur), cz = colZ(cur);
                    for (int dx = -1; dx <= 1; dx++) {
                        for (int dz = -1; dz <= 1; dz++) {
                            if (dx == 0 && dz == 0) continue;
                            long nb = colKey(cx + dx, cz + dz);
                            if (tallCols.contains(nb) && visitedTall.add(nb)) {
                                q.add(nb);
                            }
                        }
                    }
                }
                maxExposedRun = Math.max(maxExposedRun, run);
            }

            if (maxExposedH > tc.maxExposedWallHeight() && maxExposedRun >= tc.maxExposedWallRun()) {
                issues.add(new GeometryIssue("EXPOSED_WALL_EXCEEDED",
                        "Exposed plinth/retaining wall exceeds terrain limit: measured height=" + maxExposedH
                                + " (limit " + tc.maxExposedWallHeight() + "), contiguous run=" + maxExposedRun
                                + " cols (limit " + tc.maxExposedWallRun() + "), origGroundY=" + worstOrigY
                                + ", candidateBaseY=" + worstBaseY + ". Lower base or terrace into stepped levels!",
                        worstExposedPos));
            }
        }

        // 4. Column-by-column Cut & Fill Thickness Check
        int maxFill = 0, maxCut = 0, excessiveFillCols = 0, excessiveCutCols = 0;
        BlockPos sampleFillPos = null, sampleCutPos = null;
        if (!tc.allowFloating() && !"stilts_or_bridge".equals(tc.supportMode())) {
            // Check fill thickness on terrain/earth/plinth-tagged solid stacks
            for (Map.Entry<Long, List<Integer>> colEntry : solidYsByCol.entrySet()) {
                int x = colX(colEntry.getKey()), z = colZ(colEntry.getKey());
                int origG = terrain.originalGroundY(x, z);
                if (origG == TerrainSnapshot.NO_KNOWN_SUPPORT) continue;
                int fillTop = origG;
                for (int y = origG + 1; y < innerBox.sizeY(); y++) {
                    TaggedVoxel tv = voxels.get(new BlockPos(x, y, z));
                    if (tv == null || !isFillOrPlinthTag(tv.partTag()) || tv.shape() == BlockShape.AIR) break;
                    fillTop = y;
                }
                int fillH = fillTop - origG;
                if (fillH > maxFill) {
                    maxFill = fillH;
                    sampleFillPos = new BlockPos(x, fillTop, z);
                }
                if (fillH > tc.maxFillThickness()) excessiveFillCols++;
            }
            // Check explicit AIR excavation depth below original ground
            Map<Long, Integer> lowestAirByCol = new HashMap<>();
            for (Map.Entry<BlockPos, TaggedVoxel> e : voxels.entrySet()) {
                if (e.getValue().shape() != BlockShape.AIR) continue;
                BlockPos p = e.getKey();
                int origG = terrain.originalGroundY(p.getX(), p.getZ());
                if (origG != TerrainSnapshot.NO_KNOWN_SUPPORT && p.getY() <= origG) {
                    long ck = colKey(p.getX(), p.getZ());
                    lowestAirByCol.merge(ck, p.getY(), Math::min);
                }
            }
            for (Map.Entry<Long, Integer> e : lowestAirByCol.entrySet()) {
                int x = colX(e.getKey()), z = colZ(e.getKey());
                int origG = terrain.originalGroundY(x, z);
                int cutD = origG - e.getValue() + 1;
                if (cutD > maxCut) {
                    maxCut = cutD;
                    sampleCutPos = new BlockPos(x, e.getValue(), z);
                }
                if (cutD > tc.maxCutDepth()) excessiveCutCols++;
            }

            if (excessiveFillCols >= 6) {
                issues.add(new GeometryIssue("FILL_THICKNESS_EXCEEDED",
                        "Detected " + excessiveFillCols + " columns with fill/terrace thickness up to " + maxFill
                                + " blocks (limit " + tc.maxFillThickness() + "). Avoid thick fill-soil rings; step terraces along slope.",
                        sampleFillPos));
            }
            if (excessiveCutCols >= 6) {
                issues.add(new GeometryIssue("CUT_DEPTH_EXCEEDED",
                        "Detected " + excessiveCutCols + " columns excavated up to " + maxCut
                                + " blocks below original terrain (limit " + tc.maxCutDepth() + ").",
                        sampleCutPos));
            }
        }

        // 5. Measure Realized Anchors & Check Doorway Headroom + Walkability Access
        Map<BlockPos, TaggedVoxel> composite = new HashMap<>(siteView.upstreamVoxels());
        composite.putAll(voxels);

        Map<String, MasterPlan.AnchorSpec> measuredAnchors = measureAnchors(module, exec, composite, terrain, innerBox);

        // 5a. Door & threshold anchor headroom check (catches eaves blocking doors!)
        for (Map.Entry<BlockPos, TaggedVoxel> e : voxels.entrySet()) {
            TaggedVoxel tv = e.getValue();
            if (tv.shape() == BlockShape.DOOR && !tv.topHalf()) {
                BlockPos doorBase = e.getKey();
                if (tv.facing() != null) {
                    BlockPos front = doorBase.relative(tv.facing());
                    BlockPos blocked = findHeadroomBlocker(front, composite);
                    if (blocked != null) {
                        TaggedVoxel blocker = composite.get(blocked);
                        issues.add(new GeometryIssue("DOORWAY_HEADROOM_BLOCKED",
                                "Doorway approach in front of door at " + doorBase.toShortString()
                                        + " is blocked at " + blocked.toShortString()
                                        + " by " + (blocker != null ? blocker.partTag() + "(" + blocker.shape() + ")" : "block")
                                        + " (needs 2-block vertical headroom).",
                                blocked));
                    }
                }
            }
        }
        for (MasterPlan.AnchorSpec anchor : measuredAnchors.values()) {
            if (isWalkableAnchorRole(anchor.role())) {
                BlockPos blocked = findHeadroomBlocker(anchor.toLocalPos(), composite);
                if (blocked != null) {
                    TaggedVoxel blocker = composite.get(blocked);
                    issues.add(new GeometryIssue("ANCHOR_HEADROOM_BLOCKED",
                            "Walkable anchor '" + anchor.name() + "' (foot Y=" + anchor.y()
                                    + ") has blocked headroom at " + blocked.toShortString()
                                    + " by " + (blocker != null ? blocker.partTag() : "block") + ".",
                            blocked));
                }
            }
        }

        // 5b. Minecraft-rule Walkability BFS (step up <= 1, drop down <= 3, headroom >= 2)
        int walkableTiles = checkWalkabilityAndAccess(module, measuredAnchors, composite, terrain, innerBox, siteView, issues);

        // Build deterministic error signature for Section 6 no-progress detector
        StringBuilder sig = new StringBuilder();
        for (GeometryIssue gi : issues) {
            sig.append(gi.code());
            if (gi.samplePos() != null) sig.append("@").append(gi.samplePos().toShortString());
            sig.append(";");
        }

        return new ValidationReport(
                issues.isEmpty(),
                solidCount,
                floatingCount,
                maxExposedH,
                maxExposedRun,
                maxFill,
                maxCut,
                walkableTiles,
                measuredAnchors,
                issues,
                sig.toString()
        );
    }

    private static Map<String, MasterPlan.AnchorSpec> measureAnchors(
            MasterPlan.ModuleSpec module,
            RhinoModuleExecutor.ModuleExecResult exec,
            Map<BlockPos, TaggedVoxel> composite,
            TerrainSnapshot terrain,
            SelectionBox innerBox
    ) {
        Map<String, MasterPlan.AnchorSpec> measured = new LinkedHashMap<>();
        // Start with declared anchors from script's setAnchor(...)
        measured.putAll(exec.declaredAnchors());
        // Add any planned output anchors not explicitly set by script
        for (MasterPlan.AnchorSpec planned : module.outputAnchors()) {
            measured.putIfAbsent(planned.name(), planned);
        }
        // Snap each walkable anchor's foot Y to the ACTUAL realized solid floor top + 1 at (x, z)!
        Map<String, MasterPlan.AnchorSpec> snapped = new LinkedHashMap<>();
        for (Map.Entry<String, MasterPlan.AnchorSpec> e : measured.entrySet()) {
            MasterPlan.AnchorSpec a = e.getValue();
            if (isWalkableAnchorRole(a.role())) {
                int actualFootY = findActualFootYAt(a.x(), a.y(), a.z(), composite, terrain, innerBox);
                snapped.put(e.getKey(), a.withY(actualFootY));
            } else {
                snapped.put(e.getKey(), a);
            }
        }
        return snapped;
    }

    /**
     * Finds the actual player standing foot Y near expectedFootY at column (x, z)
     * (top of realized standable floor + 1 with 2 blocks clear headroom).
     */
    private static int findActualFootYAt(
            int x, int expectedFootY, int z,
            Map<BlockPos, TaggedVoxel> composite,
            TerrainSnapshot terrain,
            SelectionBox innerBox
    ) {
        int bestY = expectedFootY;
        int bestDist = Integer.MAX_VALUE;
        int minY = Math.max(0, expectedFootY - 6);
        int maxY = Math.min(innerBox.sizeY() - 2, expectedFootY + 6);
        for (int footY = minY; footY <= maxY; footY++) {
            boolean floorBelow = isStandableAt(x, footY - 1, z, composite, terrain);
            if (floorBelow && findHeadroomBlocker(new BlockPos(x, footY, z), composite) == null) {
                int dist = Math.abs(footY - expectedFootY);
                if (dist < bestDist) {
                    bestDist = dist;
                    bestY = footY;
                }
            }
        }
        return bestY;
    }

    private static int checkWalkabilityAndAccess(
            MasterPlan.ModuleSpec module,
            Map<String, MasterPlan.AnchorSpec> measuredAnchors,
            Map<BlockPos, TaggedVoxel> composite,
            TerrainSnapshot terrain,
            SelectionBox innerBox,
            LayeredVoxelStore.LayeredSiteView siteView,
            List<GeometryIssue> issues
    ) {
        MasterPlan.ModuleBounds b = module.bounds();
        int pad = 3;
        int minX = Math.max(0, b.minX() - pad), maxX = Math.min(innerBox.sizeX() - 1, b.maxX() + pad);
        int minZ = Math.max(0, b.minZ() - pad), maxZ = Math.min(innerBox.sizeZ() - 1, b.maxZ() + pad);

        // Seed BFS from:
        // 1) All upstream input anchors referenced by this module
        // 2) Exterior original-ground columns around the module perimeter
        // 3) Dry dock landings that can be reached from an adjacent open water column
        Set<BlockPos> visited = new HashSet<>();
        Queue<BlockPos> q = new ArrayDeque<>();

        for (String inName : module.inputAnchors()) {
            MasterPlan.AnchorSpec up = siteView.getAnchor(inName);
            if (up != null) {
                BlockPos foot = up.toLocalPos();
                if (visited.add(foot)) q.add(foot);
            }
        }

        // Seed perimeter ground points outside module bounds (or on boundary)
        for (int x = minX; x <= maxX; x++) {
            for (int z = minZ; z <= maxZ; z++) {
                boolean onOuterRim = (x == minX || x == maxX || z == minZ || z == maxZ);
                if (!onOuterRim) continue;
                int g = terrain.originalGroundY(x, z);
                if (g == TerrainSnapshot.NO_KNOWN_SUPPORT || terrain.isWater(x, z)) continue;
                BlockPos foot = new BlockPos(x, g + 1, z);
                if (foot.getY() >= 0 && foot.getY() < innerBox.sizeY() - 1
                        && isStandableAt(x, g, z, composite, terrain)
                        && findHeadroomBlocker(foot, composite) == null) {
                    if (visited.add(foot)) q.add(foot);
                }
            }
        }

        for (MasterPlan.AnchorSpec anchor : measuredAnchors.values()) {
            if (!isBoatLandingRole(anchor.role())) continue;
            BlockPos foot = anchor.toLocalPos();
            if (canLandFromWater(foot, composite, terrain) && visited.add(foot)) q.add(foot);
        }
        boolean hasAccessStart = !q.isEmpty();

        int[][] h4 = {{1,0},{-1,0},{0,1},{0,-1}};
        while (!q.isEmpty()) {
            BlockPos cur = q.poll();
            for (int[] d : h4) {
                int nx = cur.getX() + d[0], nz = cur.getZ() + d[1];
                if (nx < minX || nx > maxX || nz < minZ || nz > maxZ) continue;
                // MC rule: step up <= 1, drop down <= 3, headroom >= 2
                for (int dy = 1; dy >= -3; dy--) {
                    int ny = cur.getY() + dy;
                    if (ny < 0 || ny >= innerBox.sizeY() - 1) continue;
                    if (isStandableAt(nx, ny - 1, nz, composite, terrain)) {
                        BlockPos nextFoot = new BlockPos(nx, ny, nz);
                        if (findHeadroomBlocker(nextFoot, composite) == null) {
                            if (visited.add(nextFoot)) q.add(nextFoot);
                            break;
                        }
                    }
                }
            }
        }

        // Verify required threshold / entrance anchors are reachable if requireGroundAccess is true
        if (module.terrainConstraint().requireGroundAccess() && !module.terrainConstraint().allowFloating()) {
            for (MasterPlan.AnchorSpec anchor : measuredAnchors.values()) {
                if (!isWalkableAnchorRole(anchor.role())) continue;
                BlockPos target = anchor.toLocalPos();
                boolean reached = isNearVisited(target, visited);
                if (!reached) {
                    issues.add(new GeometryIssue("UNREACHABLE_ENTRANCE",
                            "Walkable anchor '" + anchor.name() + "' at " + target.toShortString()
                                    + " is not reachable by walking (step up<=1, drop<=3, headroom>=2) from ground, upstream access or a usable boat landing."
                                    + (hasAccessStart ? " Check the connection from the available access points."
                                    : " No usable start was found. On an island, provide a dry dock_landing beside open water."),
                            target));
                }
            }
        }
        return visited.size();
    }

    private static boolean canLandFromWater(BlockPos foot, Map<BlockPos, TaggedVoxel> composite, TerrainSnapshot terrain) {
        int x = foot.getX(), y = foot.getY(), z = foot.getZ();
        if (y <= terrain.waterSurfaceY(x, z)
                || !isStandableAt(x, y - 1, z, composite, terrain)
                || findHeadroomBlocker(foot, composite) != null) return false;

        for (Direction direction : Direction.Plane.HORIZONTAL) {
            BlockPos neighbor = foot.relative(direction);
            int waterY = terrain.waterSurfaceY(neighbor.getX(), neighbor.getZ());
            // Require a deck at, or at most one block above, the adjacent water block's top.
            if (waterY == TerrainSnapshot.NO_KNOWN_SUPPORT || y - waterY < 1 || y - waterY > 2) continue;
            BlockPos water = new BlockPos(neighbor.getX(), waterY, neighbor.getZ());
            TaggedVoxel overlay = composite.get(water);
            if ((overlay == null || overlay.shape() == BlockShape.WATER)
                    && findHeadroomBlocker(water.above(), composite) == null) return true;
        }
        return false;
    }

    private static boolean isNearVisited(BlockPos target, Set<BlockPos> visited) {
        for (int dx = -1; dx <= 1; dx++) {
            for (int dy = -1; dy <= 1; dy++) {
                for (int dz = -1; dz <= 1; dz++) {
                    if (visited.contains(target.offset(dx, dy, dz))) return true;
                }
            }
        }
        return false;
    }

    private static boolean isStandableAt(int x, int y, int z, Map<BlockPos, TaggedVoxel> composite, TerrainSnapshot terrain) {
        BlockPos p = new BlockPos(x, y, z);
        TaggedVoxel tv = composite.get(p);
        if (tv != null) {
            return tv.shape() == BlockShape.BLOCK || tv.shape() == BlockShape.PILLAR
                    || tv.shape() == BlockShape.STAIRS || tv.shape() == BlockShape.SLAB
                    || tv.shape() == BlockShape.GLASS || tv.shape() == BlockShape.GLOW;
        }
        int origG = terrain.originalGroundY(x, z);
        return origG != TerrainSnapshot.NO_KNOWN_SUPPORT && y <= origG && !terrain.isWater(x, z);
    }

    private static BlockPos findHeadroomBlocker(BlockPos footPos, Map<BlockPos, TaggedVoxel> composite) {
        for (int dy = 0; dy <= 1; dy++) {
            BlockPos p = footPos.above(dy);
            TaggedVoxel tv = composite.get(p);
            if (tv != null && isHeadroomBlocking(tv.shape())) {
                return p;
            }
        }
        return null;
    }

    private static boolean isHeadroomBlocking(BlockShape s) {
        return s != BlockShape.AIR && s != BlockShape.TORCH && s != BlockShape.CARPET
                && s != BlockShape.DOOR && s != BlockShape.LANTERN;
    }

    private static boolean isStructural(BlockShape s) {
        return s != BlockShape.AIR && s != BlockShape.WATER && s != BlockShape.LEAVES
                && s != BlockShape.LANTERN && s != BlockShape.TORCH && s != BlockShape.CHAIN
                && s != BlockShape.CARPET && s != BlockShape.FLOWER_POT;
    }

    private static boolean isFillOrPlinthTag(String tag) {
        if (tag == null) return false;
        String t = tag.toLowerCase(Locale.ROOT);
        return t.contains("earth") || t.contains("dirt") || t.contains("fill") || t.contains("soil")
                || t.contains("terrace") || t.contains("plinth") || t.contains("foundation")
                || t.contains("platform") || t.contains("terrain") || t.contains("mound");
    }

    private static boolean isBoatLandingRole(String role) {
        return "dock_landing".equalsIgnoreCase(role) || "boat_landing".equalsIgnoreCase(role)
                || "harbor_landing".equalsIgnoreCase(role);
    }

    static boolean isWalkableAnchorRole(String role) {
        if (role == null) return false;
        String r = role.toLowerCase(Locale.ROOT);
        return isBoatLandingRole(r) || r.contains("threshold") || r.contains("entrance") || r.contains("gate")
                || r.contains("road") || r.contains("bridge") || r.contains("terrace")
                || r.contains("stair") || r.contains("passage") || r.contains("dock") || r.contains("walkway");
    }

    private static boolean touchesUpstreamSolid(BlockPos p, Map<BlockPos, TaggedVoxel> upstream) {
        if (upstream.isEmpty()) return false;
        int[][] dirs = {{0,0,0},{0,-1,0},{1,0,0},{-1,0,0},{0,0,1},{0,0,-1}};
        for (int[] d : dirs) {
            if (isUpstreamSolid(p.offset(d[0], d[1], d[2]), upstream)) return true;
        }
        return false;
    }

    private static boolean isUpstreamSolid(BlockPos p, Map<BlockPos, TaggedVoxel> upstream) {
        TaggedVoxel tv = upstream.get(p);
        return tv != null && isStructural(tv.shape());
    }

    private static boolean hasRetainedFillBehind(BlockPos wall, Direction inward,
                                                 Set<BlockPos> solids, Map<BlockPos, TaggedVoxel> upstream) {
        // Check four blocks of depth and a lateral neighbor at the back. This excludes normal thick walls
        // while still detecting solid platforms, including when their tags do not identify them as fill.
        int depth = 4;
        for (int distance = 1; distance <= depth; distance++) {
            BlockPos pos = wall.relative(inward, distance);
            if (!solids.contains(pos) && !isUpstreamSolid(pos, upstream)) return false;
        }
        BlockPos back = wall.relative(inward, depth);
        BlockPos left = back.relative(inward.getCounterClockWise());
        BlockPos right = back.relative(inward.getClockWise());
        return solids.contains(left) || isUpstreamSolid(left, upstream)
                || solids.contains(right) || isUpstreamSolid(right, upstream);
    }

    private static boolean hasSolidAtOrAbove(int x, int z, int yMin, Set<BlockPos> solids, Map<BlockPos, TaggedVoxel> upstream) {
        for (int dy = 0; dy <= 2; dy++) {
            BlockPos p = new BlockPos(x, yMin + dy, z);
            if (solids.contains(p) || isUpstreamSolid(p, upstream)) return true;
        }
        return false;
    }

    private static long colKey(int x, int z) {
        return (((long) x) << 32) | (z & 0xFFFFFFFFL);
    }
    private static int colX(long k) { return (int) (k >> 32); }
    private static int colZ(long k) { return (int) k; }
}
