package com.smartbuilder.ai.master;

import com.smartbuilder.ai.BlueprintDslCompiler;
import com.smartbuilder.ai.VoxelScriptEngine.BlockShape;
import com.smartbuilder.ai.VoxelScriptEngine.ScriptResult;
import com.smartbuilder.ai.VoxelScriptEngine.TaggedVoxel;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Layered per-module voxel & compiled-block store (Section 2 of Master Architect Spec).
 *
 * Semantics:
 * - Each module writes to its own isolated ModuleLayer (candidate or accepted).
 * - Absent coordinates in an upper layer fall through to lower accepted layers / original terrain.
 * - Explicit BlockShape.AIR carves/erases lower layers.
 * - Replacing a module layer (e.g. shortening overhanging eaves) automatically retracts old blocks.
 * - Tracks measured realized anchors and flags dependent modules when an anchor moves!
 */
public final class LayeredVoxelStore {

    public record ModuleLayer(
            String moduleId,
            int version,
            String script,
            Map<BlockPos, TaggedVoxel> voxels,
            Map<String, MasterPlan.AnchorSpec> measuredAnchors,
            Map<String, BlueprintDslCompiler.PaletteEntry> palette,
            Map<BlockPos, BlockState> compiledBlocks,
            long geometryFingerprint,
            long materialFingerprint
    ) {}

    private final TerrainSnapshot terrain;
    private final Map<String, ModuleLayer> acceptedLayers = new LinkedHashMap<>();
    private final Map<String, MasterPlan.AnchorSpec> acceptedAnchors = new LinkedHashMap<>();
    private final Map<String, BlueprintDslCompiler.PaletteEntry> sharedPalette = new LinkedHashMap<>();
    @Nullable
    private ModuleLayer activeCandidate = null;

    public LayeredVoxelStore(TerrainSnapshot terrain) {
        this.terrain = terrain;
    }

    public TerrainSnapshot terrain() {
        return terrain;
    }

    public synchronized void setActiveCandidate(@Nullable ModuleLayer candidate) {
        this.activeCandidate = candidate;
    }

    @Nullable
    public synchronized ModuleLayer getActiveCandidate() {
        return activeCandidate;
    }

    @Nullable
    public synchronized ModuleLayer getAcceptedLayer(String moduleId) {
        return acceptedLayers.get(moduleId);
    }

    public synchronized Map<String, ModuleLayer> getAcceptedLayersSnapshot() {
        return new LinkedHashMap<>(acceptedLayers);
    }

    public synchronized Map<String, MasterPlan.AnchorSpec> getAcceptedAnchorsSnapshot() {
        return new LinkedHashMap<>(acceptedAnchors);
    }

    public synchronized Map<String, BlueprintDslCompiler.PaletteEntry> getSharedPaletteSnapshot() {
        return new LinkedHashMap<>(sharedPalette);
    }

    public synchronized void mergeSharedPalette(Map<String, BlueprintDslCompiler.PaletteEntry> entries) {
        if (entries != null) {
            sharedPalette.putAll(entries);
        }
    }

    /**
     * Publishes a verified candidate layer as the accepted version for its module.
     * Returns the set of anchor names whose realized coordinates changed compared to prior version
     * (so the scheduler can mark downstream dependent modules for re-verification!).
     */
    public synchronized Set<String> commitCandidate(ModuleLayer layer) {
        Set<String> driftedAnchors = new LinkedHashSet<>();
        ModuleLayer previousLayer = acceptedLayers.get(layer.moduleId());
        if (previousLayer != null) {
            for (String anchor : previousLayer.measuredAnchors().keySet()) {
                if (!layer.measuredAnchors().containsKey(anchor)) {
                    acceptedAnchors.remove(anchor);
                    driftedAnchors.add(anchor);
                }
            }
        }
        for (Map.Entry<String, MasterPlan.AnchorSpec> e : layer.measuredAnchors().entrySet()) {
            MasterPlan.AnchorSpec prev = acceptedAnchors.get(e.getKey());
            if (prev != null && !prev.toLocalPos().equals(e.getValue().toLocalPos())) {
                driftedAnchors.add(e.getKey());
            }
            acceptedAnchors.put(e.getKey(), e.getValue());
        }
        acceptedLayers.put(layer.moduleId(), layer);
        sharedPalette.putAll(layer.palette());
        if (activeCandidate != null && activeCandidate.moduleId().equals(layer.moduleId())) {
            activeCandidate = null;
        }
        return driftedAnchors;
    }

    /**
     * Removes a previously accepted layer (e.g., during re-plan).
     */
    public synchronized void removeAcceptedLayer(String moduleId) {
        ModuleLayer removed = acceptedLayers.remove(moduleId);
        if (removed != null) {
            for (String a : removed.measuredAnchors().keySet()) {
                acceptedAnchors.remove(a);
            }
        }
    }

    /**
     * Reorders accepted layers bottom-to-top. Layers named in requestedOrder come first in that order;
     * any remaining accepted layers follow in their prior relative order.
     */
    public synchronized List<String> reorderAcceptedLayers(List<String> requestedOrder) {
        LinkedHashMap<String, ModuleLayer> reordered = new LinkedHashMap<>();
        if (requestedOrder != null) {
            for (String id : requestedOrder) {
                if (id != null && acceptedLayers.containsKey(id) && !reordered.containsKey(id)) {
                    reordered.put(id, acceptedLayers.get(id));
                }
            }
        }
        for (Map.Entry<String, ModuleLayer> entry : acceptedLayers.entrySet()) {
            reordered.putIfAbsent(entry.getKey(), entry.getValue());
        }
        acceptedLayers.clear();
        acceptedLayers.putAll(reordered);
        return List.copyOf(acceptedLayers.keySet());
    }

    /**
     * Computes tight inclusive local bounds over non-AIR voxels (falling back to all voxels if air-only).
     */
    public static MasterPlan.ModuleBounds computeLayerBounds(Map<BlockPos, TaggedVoxel> voxels) {
        if (voxels == null || voxels.isEmpty()) {
            return new MasterPlan.ModuleBounds(0, 0, 0, 0, 0, 0);
        }
        int minX = Integer.MAX_VALUE, minY = Integer.MAX_VALUE, minZ = Integer.MAX_VALUE;
        int maxX = Integer.MIN_VALUE, maxY = Integer.MIN_VALUE, maxZ = Integer.MIN_VALUE;
        boolean foundNonAir = false;
        for (Map.Entry<BlockPos, TaggedVoxel> e : voxels.entrySet()) {
            if (e.getValue() == null || e.getValue().shape() == BlockShape.AIR) continue;
            BlockPos p = e.getKey();
            foundNonAir = true;
            if (p.getX() < minX) minX = p.getX();
            if (p.getY() < minY) minY = p.getY();
            if (p.getZ() < minZ) minZ = p.getZ();
            if (p.getX() > maxX) maxX = p.getX();
            if (p.getY() > maxY) maxY = p.getY();
            if (p.getZ() > maxZ) maxZ = p.getZ();
        }
        if (!foundNonAir) {
            for (BlockPos p : voxels.keySet()) {
                if (p.getX() < minX) minX = p.getX();
                if (p.getY() < minY) minY = p.getY();
                if (p.getZ() < minZ) minZ = p.getZ();
                if (p.getX() > maxX) maxX = p.getX();
                if (p.getY() > maxY) maxY = p.getY();
                if (p.getZ() > maxZ) maxZ = p.getZ();
            }
        }
        return new MasterPlan.ModuleBounds(minX, minY, minZ, maxX, maxY, maxZ);
    }

    /**
     * Produces the merged whitebox TaggedVoxel map across all accepted layers + optional candidate.
     * If a candidate exists for an already-accepted moduleId, it replaces that module's old layer
     * cleanly (retracting shortened eaves / removed blocks!).
     */
    public synchronized Map<BlockPos, TaggedVoxel> compositeVoxels(boolean includeCandidate) {
        Map<BlockPos, TaggedVoxel> merged = new HashMap<>();
        String candId = (includeCandidate && activeCandidate != null) ? activeCandidate.moduleId() : null;

        for (ModuleLayer layer : acceptedLayers.values()) {
            if (layer.moduleId().equals(candId)) {
                applyLayerVoxels(merged, activeCandidate.voxels());
            } else {
                applyLayerVoxels(merged, layer.voxels());
            }
        }
        if (candId != null && !acceptedLayers.containsKey(candId)) {
            applyLayerVoxels(merged, activeCandidate.voxels());
        }
        return merged;
    }

    private static void applyLayerVoxels(Map<BlockPos, TaggedVoxel> target, Map<BlockPos, TaggedVoxel> layer) {
        for (Map.Entry<BlockPos, TaggedVoxel> e : layer.entrySet()) {
            // Explicit AIR stays in map so real world terrain beneath gets carved out!
            target.put(e.getKey(), e.getValue());
        }
    }

    /**
     * Produces the single-source-of-truth compiled BlockState map used by BOTH Ponder preview
     * AND BlueprintDslCompiler.computeDiffBlueprint / LitematicExporter / Blueprint Cannon!
     */
    public synchronized Map<BlockPos, BlockState> compositeCompiledBlocks(boolean includeCandidate) {
        Map<BlockPos, BlockState> merged = new HashMap<>();
        String candId = (includeCandidate && activeCandidate != null) ? activeCandidate.moduleId() : null;

        for (ModuleLayer layer : acceptedLayers.values()) {
            ModuleLayer eff = layer.moduleId().equals(candId) ? activeCandidate : layer;
            applyLayerBlocks(merged, eff);
        }
        if (candId != null && !acceptedLayers.containsKey(candId)) {
            applyLayerBlocks(merged, activeCandidate);
        }
        return merged;
    }

    private static void applyLayerBlocks(Map<BlockPos, BlockState> target, ModuleLayer layer) {
        if (layer.compiledBlocks() != null && !layer.compiledBlocks().isEmpty()) {
            target.putAll(layer.compiledBlocks());
        } else {
            // Fallback to whitebox BlockStates if not yet painted
            target.putAll(BlueprintDslCompiler.renderWhitebox(layer.voxels()));
        }
    }

    /**
     * Packages the final accepted composite voxels into a standard ScriptResult for PonderSessionState.
     */
    public synchronized ScriptResult toCompositeScriptResult(boolean includeCandidate) {
        Map<BlockPos, TaggedVoxel> merged = compositeVoxels(includeCandidate);
        Set<String> usedTags = new LinkedHashSet<>();
        Map<String, Set<BlockShape>> tagShapes = new HashMap<>();
        for (TaggedVoxel tv : merged.values()) {
            if (tv.shape() == BlockShape.AIR) continue;
            usedTags.add(tv.partTag());
            tagShapes.computeIfAbsent(tv.partTag(), k -> new LinkedHashSet<>()).add(tv.shape());
        }
        return new ScriptResult(merged, usedTags, tagShapes, 0, Set.of(), List.of());
    }

    /**
     * Read-only view of the site + already-accepted upstream modules (excluding the currently executing module)
     * so downstream modules (e.g., bridge or approach stairs) read the REAL generated terrace height!
     */
    public synchronized LayeredSiteView createReadOnlyUpstreamView(String excludeModuleId) {
        Map<BlockPos, TaggedVoxel> upstream = new HashMap<>();
        Map<BlockPos, String> owners = new HashMap<>();
        Map<String, MasterPlan.ModuleBounds> bounds = new LinkedHashMap<>();
        Map<String, MasterPlan.AnchorSpec> anchors = new LinkedHashMap<>();
        for (ModuleLayer layer : acceptedLayers.values()) {
            if (layer.moduleId().equals(excludeModuleId)) continue;
            upstream.putAll(layer.voxels());
            for (BlockPos p : layer.voxels().keySet()) {
                owners.put(p, layer.moduleId());
            }
            bounds.put(layer.moduleId(), computeLayerBounds(layer.voxels()));
            anchors.putAll(layer.measuredAnchors());
        }
        return new LayeredSiteView(terrain, upstream, anchors, owners, bounds);
    }

    public static final class LayeredSiteView {
        private final TerrainSnapshot terrain;
        private final Map<BlockPos, TaggedVoxel> upstreamVoxels;
        private final Map<String, MasterPlan.AnchorSpec> upstreamAnchors;
        private final Map<BlockPos, String> upstreamOwners;
        private final Map<String, MasterPlan.ModuleBounds> upstreamBounds;
        private final Map<Long, Integer> effectiveGroundCache = new HashMap<>();

        public LayeredSiteView(
                TerrainSnapshot terrain,
                Map<BlockPos, TaggedVoxel> upstreamVoxels,
                Map<String, MasterPlan.AnchorSpec> upstreamAnchors
        ) {
            this(terrain, upstreamVoxels, upstreamAnchors, Map.of(), Map.of());
        }

        public LayeredSiteView(
                TerrainSnapshot terrain,
                Map<BlockPos, TaggedVoxel> upstreamVoxels,
                Map<String, MasterPlan.AnchorSpec> upstreamAnchors,
                Map<BlockPos, String> upstreamOwners,
                Map<String, MasterPlan.ModuleBounds> upstreamBounds
        ) {
            this.terrain = terrain;
            this.upstreamVoxels = Collections.unmodifiableMap(upstreamVoxels);
            this.upstreamAnchors = Collections.unmodifiableMap(upstreamAnchors);
            this.upstreamOwners = Collections.unmodifiableMap(upstreamOwners);
            this.upstreamBounds = Collections.unmodifiableMap(new LinkedHashMap<>(upstreamBounds));
        }

        public TerrainSnapshot terrain() { return terrain; }
        public Map<BlockPos, TaggedVoxel> upstreamVoxels() { return upstreamVoxels; }
        public Map<String, MasterPlan.AnchorSpec> upstreamAnchors() { return upstreamAnchors; }
        @Nullable public String ownerAt(BlockPos pos) { return upstreamOwners.get(pos); }
        public Map<String, MasterPlan.ModuleBounds> upstreamBounds() { return upstreamBounds; }
        public List<String> upstreamStepOrder() { return List.copyOf(upstreamBounds.keySet()); }

        @Nullable
        public MasterPlan.AnchorSpec getAnchor(String name) {
            return upstreamAnchors.get(name);
        }

        public int originalGroundY(int lx, int lz) {
            return terrain.originalGroundY(lx, lz);
        }

        public boolean hasKnownSupport(int lx, int lz) {
            return terrain.hasKnownSupport(lx, lz) || hasUpstreamSolidColumn(lx, lz);
        }

        private boolean hasUpstreamSolidColumn(int lx, int lz) {
            for (int y = terrain.sizeY() - 1; y >= 0; y--) {
                TaggedVoxel tv = upstreamVoxels.get(new BlockPos(lx, y, lz));
                if (tv != null && isGroundSupporting(tv.shape())) return true;
            }
            return false;
        }

        /**
         * Effective ground surface Y at (lx, lz), seeing accepted upstream modules overlaid on original terrain!
         */
        public int effectiveGroundY(int lx, int lz) {
            if (!terrain.inXZ(lx, lz)) return 0;
            long key = (((long) lx) << 32) | (lz & 0xFFFFFFFFL);
            return effectiveGroundCache.computeIfAbsent(key, k -> {
                int orig = terrain.originalGroundY(lx, lz);
                int topY = orig;
                for (int y = terrain.sizeY() - 1; y >= 0; y--) {
                    TaggedVoxel tv = upstreamVoxels.get(new BlockPos(lx, y, lz));
                    if (tv != null) {
                        if (tv.shape() == BlockShape.AIR) {
                            if (y == topY) topY--; // carved
                        } else if (isGroundSupporting(tv.shape())) {
                            if (topY == TerrainSnapshot.NO_KNOWN_SUPPORT || y > topY) {
                                topY = y;
                            }
                            break;
                        }
                    }
                }
                return topY == TerrainSnapshot.NO_KNOWN_SUPPORT ? 0 : Math.max(0, topY);
            });
        }

        public boolean isWater(int lx, int lz) {
            return terrain.isWater(lx, lz);
        }

        private static boolean isGroundSupporting(BlockShape s) {
            return s == BlockShape.BLOCK || s == BlockShape.PILLAR || s == BlockShape.STAIRS
                    || s == BlockShape.SLAB || s == BlockShape.GLASS || s == BlockShape.GLOW;
        }
    }

    /**
     * Computes a deterministic 64-bit fingerprint of a module's voxel geometry for no-progress detection.
     */
    public static long computeGeometryFingerprint(Map<BlockPos, TaggedVoxel> voxels) {
        List<BlockPos> keys = new ArrayList<>(voxels.keySet());
        keys.sort((a, b) -> {
            int c = Integer.compare(a.getY(), b.getY());
            if (c != 0) return c;
            c = Integer.compare(a.getX(), b.getX());
            if (c != 0) return c;
            return Integer.compare(a.getZ(), b.getZ());
        });
        long h = 0xcbf29ce484222325L;
        for (BlockPos p : keys) {
            TaggedVoxel tv = voxels.get(p);
            h = mix(h, p.getX());
            h = mix(h, p.getY());
            h = mix(h, p.getZ());
            h = mix(h, tv.shape().ordinal());
            h = mix(h, tv.partTag().hashCode());
            h = mix(h, tv.facing() == null ? -1 : tv.facing().ordinal());
            h = mix(h, tv.axis() == null ? -1 : tv.axis().ordinal());
            h = mix(h, (tv.topHalf() ? 2 : 0) | (tv.openOrHanging() ? 1 : 0));
        }
        return h;
    }

    /**
     * Computes a deterministic 64-bit fingerprint of actual compiled real blocks (for color-retry no-progress detection).
     */
    public static long computeMaterialFingerprint(Map<BlockPos, BlockState> blocks) {
        if (blocks == null || blocks.isEmpty()) return 0L;
        List<BlockPos> keys = new ArrayList<>(blocks.keySet());
        keys.sort((a, b) -> {
            int c = Integer.compare(a.getY(), b.getY());
            if (c != 0) return c;
            c = Integer.compare(a.getX(), b.getX());
            if (c != 0) return c;
            return Integer.compare(a.getZ(), b.getZ());
        });
        long h = 0xcbf29ce484222325L;
        for (BlockPos p : keys) {
            BlockState s = blocks.get(p);
            h = mix(h, p.getX());
            h = mix(h, p.getY());
            h = mix(h, p.getZ());
            h = mix(h, s != null ? s.toString().hashCode() : 0);
        }
        return h;
    }

    private static long mix(long h, int v) {
        h ^= (v & 0xFFFFFFFFL);
        return h * 0x100000001b3L;
    }
}
