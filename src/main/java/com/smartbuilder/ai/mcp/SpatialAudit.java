package com.smartbuilder.ai.mcp;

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
 * Pure objective spatial diagnostics for Agent-native MCP feedback.
 * NEVER blocks or rejects construction — reports layer overwrites and anchor obstructions as facts.
 */
public final class SpatialAudit {
    private SpatialAudit() {}

    public record StepOverlap(String stepId, int overwritten, int carved, List<String> samples) {}

    public record OverlapReport(List<StepOverlap> overlaps, int totalOverwritten, int totalCarved) {
        public String formatLine() {
            if (totalOverwritten == 0) {
                return "Overlap check: clean (0 blocks of other steps overwritten)";
            }
            List<String> parts = new ArrayList<>();
            for (StepOverlap o : overlaps) {
                StringBuilder sb = new StringBuilder();
                sb.append(o.stepId()).append(" (").append(o.overwritten()).append(" blocks");
                if (o.carved() > 0) sb.append(", ").append(o.carved()).append(" carved");
                if (!o.samples().isEmpty()) {
                    sb.append("; e.g. ").append(String.join(", ", o.samples()));
                }
                sb.append(')');
                parts.add(sb.toString());
            }
            return "Overlap check: overwrote " + String.join(", ", parts);
        }
    }

    public record AnchorIssue(MasterPlan.AnchorSpec anchor, String kind, String detail) {}

    public record AnchorAuditReport(int checkedCount, List<AnchorIssue> issues) {
        public String formatLine() {
            if (checkedCount == 0) {
                return "Anchor check: 0 walkable/entrance anchors declared";
            }
            if (issues.isEmpty()) {
                return "Anchor check: " + checkedCount + "/" + checkedCount + " clear";
            }
            List<String> parts = new ArrayList<>();
            for (AnchorIssue issue : issues) {
                MasterPlan.AnchorSpec a = issue.anchor();
                parts.add(a.name() + " (" + a.x() + "," + a.y() + "," + a.z() + " " + a.facing()
                        + ") " + issue.kind() + " " + issue.detail());
            }
            return "Anchor check WARNING (" + issues.size() + "/" + checkedCount + " issues): "
                    + String.join("; ", parts);
        }
    }

    private static final class MutableOverlap {
        int overwritten;
        int carved;
        final List<String> samples = new ArrayList<>(3);

        void record(BlockPos pos, boolean isCarve) {
            overwritten++;
            if (isCarve) carved++;
            if (samples.size() < 3) {
                samples.add("(" + pos.getX() + "," + pos.getY() + "," + pos.getZ() + ")");
            }
        }
    }

    public static OverlapReport auditCandidateOverlaps(
            LayeredVoxelStore store,
            String targetStepId,
            Map<BlockPos, TaggedVoxel> candidateVoxels
    ) {
        Map<BlockPos, String> existingOwners = new HashMap<>();
        for (LayeredVoxelStore.ModuleLayer layer : store.getAcceptedLayersSnapshot().values()) {
            if (layer.moduleId().equals(targetStepId)) continue;
            for (Map.Entry<BlockPos, TaggedVoxel> e : layer.voxels().entrySet()) {
                if (e.getValue() == null || e.getValue().shape() == BlockShape.AIR) {
                    existingOwners.remove(e.getKey());
                } else {
                    existingOwners.put(e.getKey(), layer.moduleId());
                }
            }
        }
        if (existingOwners.isEmpty() || candidateVoxels == null || candidateVoxels.isEmpty()) {
            return new OverlapReport(List.of(), 0, 0);
        }
        Map<String, MutableOverlap> byStep = new LinkedHashMap<>();
        int total = 0;
        int totalCarved = 0;
        for (Map.Entry<BlockPos, TaggedVoxel> e : candidateVoxels.entrySet()) {
            String owner = existingOwners.get(e.getKey());
            if (owner == null) continue;
            boolean carve = e.getValue() == null || e.getValue().shape() == BlockShape.AIR;
            byStep.computeIfAbsent(owner, k -> new MutableOverlap()).record(e.getKey(), carve);
            total++;
            if (carve) totalCarved++;
        }
        return toReport(byStep, total, totalCarved);
    }

    public static OverlapReport auditCompositeOverlaps(LayeredVoxelStore store) {
        Map<BlockPos, String> owners = new HashMap<>();
        Map<String, MutableOverlap> byPair = new LinkedHashMap<>();
        int total = 0;
        int totalCarved = 0;
        for (LayeredVoxelStore.ModuleLayer layer : store.getAcceptedLayersSnapshot().values()) {
            String id = layer.moduleId();
            for (Map.Entry<BlockPos, TaggedVoxel> e : layer.voxels().entrySet()) {
                BlockPos pos = e.getKey();
                boolean carve = e.getValue() == null || e.getValue().shape() == BlockShape.AIR;
                String prev = owners.get(pos);
                if (prev != null && !prev.equals(id)) {
                    byPair.computeIfAbsent(id + "->" + prev, k -> new MutableOverlap()).record(pos, carve);
                    total++;
                    if (carve) totalCarved++;
                }
                if (carve) owners.remove(pos);
                else owners.put(pos, id);
            }
        }
        return toReport(byPair, total, totalCarved);
    }

    private static OverlapReport toReport(Map<String, MutableOverlap> map, int total, int totalCarved) {
        List<StepOverlap> list = new ArrayList<>();
        for (Map.Entry<String, MutableOverlap> e : map.entrySet()) {
            MutableOverlap m = e.getValue();
            list.add(new StepOverlap(e.getKey(), m.overwritten, m.carved, List.copyOf(m.samples)));
        }
        return new OverlapReport(list, total, totalCarved);
    }

    public static AnchorAuditReport auditAnchors(
            SelectionBox innerBox,
            TerrainSnapshot terrain,
            @Nullable WorldReference world,
            Map<String, MasterPlan.AnchorSpec> anchors,
            Map<BlockPos, BlockState> compositeBlocks
    ) {
        if (anchors == null || anchors.isEmpty()) {
            return new AnchorAuditReport(0, List.of());
        }
        int checked = 0;
        List<AnchorIssue> issues = new ArrayList<>();
        for (MasterPlan.AnchorSpec a : anchors.values()) {
            if (!shouldAuditAnchor(a)) continue;
            checked++;
            int[] dir = cardinalDelta(a.facing());
            int dx = dir[0];
            int dz = dir[1];
            int x = a.x(), y = a.y(), z = a.z();

            AnchorIssue blocked = checkBlocked(innerBox, world, compositeBlocks, a, x, y, z, dx, dz);
            if (blocked != null) {
                issues.add(blocked);
                continue;
            }
            AnchorIssue drop = checkSupport(innerBox, terrain, world, compositeBlocks, a, x, y, z, dx, dz);
            if (drop != null) {
                issues.add(drop);
            }
        }
        return new AnchorAuditReport(checked, issues);
    }

    public static String formatSceneAudit(
            LayeredVoxelStore store,
            SelectionBox innerBox,
            TerrainSnapshot terrain,
            @Nullable WorldReference world
    ) {
        Map<String, LayeredVoxelStore.ModuleLayer> layers = store.getAcceptedLayersSnapshot();
        StringBuilder sb = new StringBuilder();
        sb.append("=== SCENE AUDIT ===\n");
        sb.append("Layer stack (bottom -> top, ").append(layers.size()).append(" steps):\n");
        if (layers.isEmpty()) {
            sb.append("  (none)\n");
        } else {
            int idx = 1;
            for (LayeredVoxelStore.ModuleLayer layer : layers.values()) {
                MasterPlan.ModuleBounds b = LayeredVoxelStore.computeLayerBounds(layer.voxels());
                sb.append("  ").append(idx++).append(". ").append(layer.moduleId())
                        .append(" v").append(layer.version())
                        .append(" blocks=").append(layer.voxels().size())
                        .append(" bounds=").append(b.toShortString())
                        .append('\n');
            }
        }
        OverlapReport overlaps = auditCompositeOverlaps(store);
        sb.append(overlaps.formatLine()).append('\n');

        Map<String, MasterPlan.AnchorSpec> anchors = store.getAcceptedAnchorsSnapshot();
        Map<BlockPos, BlockState> composite = store.compositeCompiledBlocks(false);
        AnchorAuditReport anchorReport = auditAnchors(innerBox, terrain, world, anchors, composite);
        sb.append(anchorReport.formatLine()).append('\n');

        if (!anchors.isEmpty()) {
            sb.append("Anchors (").append(anchors.size()).append("):\n");
            for (MasterPlan.AnchorSpec a : anchors.values()) {
                sb.append("  - ").append(a.name()).append(": (")
                        .append(a.x()).append(',').append(a.y()).append(',').append(a.z())
                        .append(") role=").append(a.role()).append(" facing=").append(a.facing()).append('\n');
            }
        }
        return sb.toString().trim();
    }

    private static boolean shouldAuditAnchor(MasterPlan.AnchorSpec a) {
        String role = a.role() == null ? "" : a.role().toLowerCase(Locale.ROOT);
        if (role.contains("landmark") || role.contains("roof") || role.contains("chimney") || role.contains("spire")) {
            return false;
        }
        return true;
    }

    private static int[] cardinalDelta(@Nullable String facing) {
        if (facing == null) return new int[]{0, 1};
        return switch (facing.toLowerCase(Locale.ROOT)) {
            case "north" -> new int[]{0, -1};
            case "south" -> new int[]{0, 1};
            case "east" -> new int[]{1, 0};
            case "west" -> new int[]{-1, 0};
            default -> new int[]{0, 1};
        };
    }

    @Nullable
    private static AnchorIssue checkBlocked(
            SelectionBox innerBox,
            @Nullable WorldReference world,
            Map<BlockPos, BlockState> compositeBlocks,
            MasterPlan.AnchorSpec a,
            int x, int y, int z, int dx, int dz
    ) {
        int[][] checks = {
                {x, y, z},
                {x, y + 1, z},
                {x + dx, y, z + dz},
                {x + dx, y + 1, z + dz}
        };
        for (int[] c : checks) {
            if (!inBounds(innerBox, c[0], c[1], c[2])) continue;
            BlockPos p = new BlockPos(c[0], c[1], c[2]);
            BlockState s = resolveBlockState(compositeBlocks, world, p);
            if (!isPassable(s)) {
                return new AnchorIssue(a, "BLOCKED_FRONT",
                        "at (" + c[0] + "," + c[1] + "," + c[2] + ")=" + blockId(s));
            }
        }
        return null;
    }

    @Nullable
    private static AnchorIssue checkSupport(
            SelectionBox innerBox,
            TerrainSnapshot terrain,
            @Nullable WorldReference world,
            Map<BlockPos, BlockState> compositeBlocks,
            MasterPlan.AnchorSpec a,
            int x, int y, int z, int dx, int dz
    ) {
        if (!hasFootingAt(innerBox, terrain, world, compositeBlocks, x, y, z)) {
            return new AnchorIssue(a, "FLOATING_DROP", "below (" + x + "," + y + "," + z + ")");
        }
        int fx = x + dx;
        int fz = z + dz;
        if (y > 0 && fx >= 0 && fx < innerBox.sizeX() && fz >= 0 && fz < innerBox.sizeZ()) {
            if (!hasFootingAt(innerBox, terrain, world, compositeBlocks, fx, y, fz)) {
                return new AnchorIssue(a, "FLOATING_DROP", "below (" + fx + "," + y + "," + fz + ")");
            }
        }
        return null;
    }

    private static boolean hasFootingAt(
            SelectionBox innerBox,
            TerrainSnapshot terrain,
            @Nullable WorldReference world,
            Map<BlockPos, BlockState> compositeBlocks,
            int x, int y, int z
    ) {
        if (y <= 0) return true;
        for (int dy = 1; dy <= 2; dy++) {
            int cy = y - dy;
            if (cy < 0) return true;
            BlockPos p = new BlockPos(x, cy, z);
            BlockState s = resolveBlockState(compositeBlocks, world, p);
            if (hasSupport(s, compositeBlocks, terrain, world, p)) return true;
        }
        return false;
    }

    @Nullable
    private static BlockState resolveBlockState(
            Map<BlockPos, BlockState> compositeBlocks,
            @Nullable WorldReference world,
            BlockPos localPos
    ) {
        if (compositeBlocks.containsKey(localPos)) {
            return compositeBlocks.get(localPos);
        }
        return world != null ? world.at(localPos.getX(), localPos.getY(), localPos.getZ()) : null;
    }

    private static boolean hasSupport(
            @Nullable BlockState state,
            Map<BlockPos, BlockState> compositeBlocks,
            TerrainSnapshot terrain,
            @Nullable WorldReference world,
            BlockPos pos
    ) {
        if (state != null && !state.isAir() && state.blocksMotion()) {
            return true;
        }
        if (world == null && !compositeBlocks.containsKey(pos)) {
            int g = terrain.originalGroundY(pos.getX(), pos.getZ());
            if (g != TerrainSnapshot.NO_KNOWN_SUPPORT && g >= pos.getY()) {
                return true;
            }
        }
        return false;
    }

    private static boolean isPassable(@Nullable BlockState state) {
        if (state == null || state.isAir()) return true;
        String path = BuiltInRegistries.BLOCK.getKey(state.getBlock()).getPath().toLowerCase(Locale.ROOT);
        if (path.contains("door") || path.contains("gate") || path.contains("trapdoor")
                || path.contains("pressure_plate") || path.contains("button")
                || path.contains("carpet") || path.contains("torch") || path.contains("lantern")
                || path.contains("sign") || path.contains("banner")
                || path.contains("grass") || path.contains("flower") || path.contains("fern")
                || path.contains("poppy") || path.contains("dandelion") || path.contains("vine")) {
            return true;
        }
        return !state.blocksMotion();
    }

    private static String blockId(BlockState state) {
        return BuiltInRegistries.BLOCK.getKey(state.getBlock()).toString();
    }

    private static boolean inBounds(SelectionBox innerBox, int x, int y, int z) {
        return x >= 0 && x < innerBox.sizeX()
                && y >= 0 && y < innerBox.sizeY()
                && z >= 0 && z < innerBox.sizeZ();
    }
}
