package com.smartbuilder.ai.master;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.smartbuilder.ai.BlueprintDslCompiler;
import com.smartbuilder.data.SelectionBox;
import net.minecraft.core.BlockPos;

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
 * Chief Architect Master Plan schema, JSON parser, DAG topological validator,
 * and pre-whitebox terrain constraint resolver (Section 2 of Master Architect Spec).
 */
public record MasterPlan(
        int planVersion,
        String title,
        String summary,
        String globalStyle,
        Map<String, String> sharedPartTags,
        List<ModuleSpec> modules
) {

    public record ModuleBounds(int minX, int minY, int minZ, int maxX, int maxY, int maxZ) {
        public boolean contains(int x, int y, int z) {
            return x >= minX && x <= maxX && y >= minY && y <= maxY && z >= minZ && z <= maxZ;
        }

        public int sizeX() { return maxX - minX + 1; }
        public int sizeY() { return maxY - minY + 1; }
        public int sizeZ() { return maxZ - minZ + 1; }

        public SelectionBox toWorldSelectionBox(SelectionBox innerBox) {
            return new SelectionBox(
                    innerBox.min().offset(minX, minY, minZ),
                    innerBox.min().offset(maxX, maxY, maxZ)
            );
        }

        public String toShortString() {
            return "[" + minX + ".." + maxX + ", " + minY + ".." + maxY + ", " + minZ + ".." + maxZ + "]";
        }
    }

    /**
     * Walkability / structural connection anchor in local inner-box coordinates.
     * For walkable passages (entrance, threshold, bridge_head, terrace_top), y is the player's foot Y!
     */
    public record AnchorSpec(
            String name,
            int x, int y, int z,
            String role,
            String facing
    ) {
        public BlockPos toLocalPos() { return new BlockPos(x, y, z); }
        public AnchorSpec withY(int newY) { return new AnchorSpec(name, x, newY, z, role, facing); }
    }

    /**
     * Pre-whitebox terrain-fit constraints resolved before module execution and preserved across retries.
     */
    public record TerrainConstraint(
            String supportMode,          // "flat_grounded" | "sloped_terraced" | "stilts_or_bridge" | "floating_special"
            int maxCutDepth,             // max vertical excavation below original ground
            int maxFillThickness,        // max vertical fill thickness above original ground (blocks huge soil rings)
            int maxExposedWallHeight,    // max continuous exposed perimeter vertical wall height above original ground
            int maxExposedWallRun,       // max consecutive perimeter columns exceeding exposed wall height
            boolean allowFloating,       // only true for explicit floating_special declarations
            boolean requireGroundAccess  // whether walkable ground/upstream path to module threshold is required
    ) {
        public static TerrainConstraint resolveForTerrain(
                String declaredMode,
                TerrainSnapshot.RegionStats regionStats,
                int declaredMaxCut,
                int declaredMaxFill,
                int declaredMaxExposedH,
                int declaredMaxExposedRun,
                boolean declaredAllowFloating,
                boolean declaredRequireAccess
        ) {
            String mode = (declaredMode == null || declaredMode.isBlank())
                    ? (regionStats.slopeSpan() >= 3 ? "sloped_terraced" : "flat_grounded")
                    : declaredMode.trim().toLowerCase(Locale.ROOT);

            boolean allowFloat = declaredAllowFloating || "floating_special".equals(mode);
            // Tight defaults on flat ground to prevent ungrounded pedestals; slope-aware limits on sloped hills
            int defCut = "flat_grounded".equals(mode) ? 2 : Math.min(8, Math.max(3, regionStats.slopeSpan() / 2 + 2));
            int defFill = "flat_grounded".equals(mode) ? 2 : Math.min(6, Math.max(3, regionStats.slopeSpan() / 2 + 1));
            int defExpH = "flat_grounded".equals(mode) ? 2 : Math.min(5, Math.max(3, regionStats.slopeSpan() / 2 + 1));
            int defExpRun = "flat_grounded".equals(mode) ? 4 : 6;

            return new TerrainConstraint(
                    mode,
                    declaredMaxCut > 0 ? declaredMaxCut : defCut,
                    declaredMaxFill > 0 ? declaredMaxFill : defFill,
                    declaredMaxExposedH > 0 ? declaredMaxExposedH : defExpH,
                    declaredMaxExposedRun > 0 ? declaredMaxExposedRun : defExpRun,
                    allowFloat,
                    declaredRequireAccess
            );
        }
    }

    public record ModuleSpec(
            String id,
            String name,
            String purpose,
            ModuleBounds bounds,
            List<String> dependsOn,
            List<String> inputAnchors,
            List<AnchorSpec> outputAnchors,
            TerrainConstraint terrainConstraint,
            List<String> acceptanceCriteria,
            String defaultCameraPreset
    ) {
        ModuleSpec withGeometry(ModuleBounds bounds, TerrainConstraint constraint) {
            return new ModuleSpec(id, name, purpose, bounds, dependsOn, inputAnchors, outputAnchors,
                    constraint, acceptanceCriteria, defaultCameraPreset);
        }
    }

    static ModuleBounds siteBounds(SelectionBox site) {
        return new ModuleBounds(0, 0, 0, site.sizeX() - 1, site.sizeY() - 1, site.sizeZ() - 1);
    }

    static ModuleSpec parseAdaptiveStep(JsonObject step, SelectionBox site, TerrainConstraint terrainPolicy) {
        return parseModule(step, getStr(step, "id", ""), siteBounds(site), terrainPolicy);
    }

    public record ValidationResult(boolean valid, List<ModuleSpec> sortedModules, List<String> errors) {}

    /**
     * Parses a MasterPlan JSON object returned by the Chief Architect LLM, clamping bounds to innerBox
     * and resolving slope-aware TerrainConstraints prior to module execution.
     */
    public static MasterPlan parse(String rawResponse, int planVersion, SelectionBox innerBox, TerrainSnapshot terrain) {
        String jsonText = BlueprintDslCompiler.extractJsonObject(rawResponse);
        JsonObject root = JsonParser.parseString(jsonText).getAsJsonObject();

        String title = getStr(root, "title", "Master Architecture");
        String summary = getStr(root, "summary", "Modular master-planned architecture.");
        String globalStyle = getStr(root, "global_style", "cohesive architectural style");

        Map<String, String> sharedTags = new LinkedHashMap<>();
        if (root.has("shared_part_tags") && root.get("shared_part_tags").isJsonObject()) {
            for (Map.Entry<String, JsonElement> e : root.getAsJsonObject("shared_part_tags").entrySet()) {
                sharedTags.put(e.getKey().trim().toLowerCase(Locale.ROOT), e.getValue().getAsString());
            }
        }

        List<ModuleSpec> modules = new ArrayList<>();
        if (root.has("modules") && root.get("modules").isJsonArray()) {
            JsonArray arr = root.getAsJsonArray("modules");
            for (JsonElement el : arr) {
                if (!el.isJsonObject()) continue;
                JsonObject m = el.getAsJsonObject();
                String id = getStr(m, "id", "mod_" + (modules.size() + 1)).trim().toLowerCase(Locale.ROOT);
                ModuleBounds bounds = parseBounds(m.get("bounds"), innerBox);
                TerrainSnapshot.RegionStats region = terrain.analyzeRegion(
                        bounds.minX(), bounds.minZ(), bounds.maxX(), bounds.maxZ());
                modules.add(parseModule(m, id, bounds, parseTerrainConstraint(m.get("terrain_constraint"), region)));
            }
        }

        return new MasterPlan(planVersion, title, summary, globalStyle, sharedTags, modules);
    }

    /**
     * Strictly validates module IDs, write bounds, dependency references, anchor references,
     * and detects dependency cycles using Kahn's topological sort.
     */
    public static ValidationResult validateAndToposort(MasterPlan plan, SelectionBox innerBox) {
        List<String> errors = new ArrayList<>();
        if (plan.modules().isEmpty()) {
            errors.add("MasterPlan contains 0 modules.");
            return new ValidationResult(false, List.of(), errors);
        }

        Map<String, ModuleSpec> byId = new LinkedHashMap<>();
        Map<String, String> anchorOwner = new HashMap<>();

        for (ModuleSpec mod : plan.modules()) {
            if (mod.id().isBlank()) {
                errors.add("Found module with empty id.");
                continue;
            }
            if (byId.containsKey(mod.id())) {
                errors.add("Duplicate module id: " + mod.id());
                continue;
            }
            byId.put(mod.id(), mod);

            ModuleBounds b = mod.bounds();
            if (b.minX() < 0 || b.minY() < 0 || b.minZ() < 0
                    || b.maxX() >= innerBox.sizeX() || b.maxY() >= innerBox.sizeY() || b.maxZ() >= innerBox.sizeZ()
                    || b.minX() > b.maxX() || b.minY() > b.maxY() || b.minZ() > b.maxZ()) {
                errors.add("Module '" + mod.id() + "' has invalid bounds " + b.toShortString()
                        + " outside innerBox [0.." + (innerBox.sizeX() - 1) + ", 0.." + (innerBox.sizeY() - 1) + ", 0.." + (innerBox.sizeZ() - 1) + "].");
            }

            for (AnchorSpec a : mod.outputAnchors()) {
                if (a.name().isBlank()) {
                    errors.add("Module '" + mod.id() + "' declares an unnamed anchor.");
                } else {
                    anchorOwner.put(a.name(), mod.id());
                }
            }
        }

        // Validate dependencies & anchor references + build DAG
        Map<String, Integer> inDegree = new LinkedHashMap<>();
        Map<String, List<String>> adj = new HashMap<>();
        for (String id : byId.keySet()) {
            inDegree.put(id, 0);
            adj.put(id, new ArrayList<>());
        }

        for (ModuleSpec mod : byId.values()) {
            Set<String> seenDeps = new HashSet<>();
            for (String dep : mod.dependsOn()) {
                if (!byId.containsKey(dep)) {
                    errors.add("Module '" + mod.id() + "' depends on unknown module '" + dep + "'.");
                    continue;
                }
                if (dep.equals(mod.id())) {
                    errors.add("Module '" + mod.id() + "' cannot depend on itself.");
                    continue;
                }
                if (seenDeps.add(dep)) {
                    adj.get(dep).add(mod.id());
                    inDegree.put(mod.id(), inDegree.get(mod.id()) + 1);
                }
            }
            for (String inAnchor : mod.inputAnchors()) {
                String owner = anchorOwner.get(inAnchor);
                if (owner == null) {
                    errors.add("Module '" + mod.id() + "' references unknown input anchor '" + inAnchor + "'.");
                } else if (!owner.equals(mod.id()) && !mod.dependsOn().contains(owner)) {
                    // Auto-wire implicit dependency if owner isn't cyclic, or flag missing dep
                    if (seenDeps.add(owner)) {
                        adj.get(owner).add(mod.id());
                        inDegree.put(mod.id(), inDegree.get(mod.id()) + 1);
                    }
                }
            }
        }

        // Kahn's algorithm for deterministic topological order & cycle detection
        Queue<String> q = new ArrayDeque<>();
        for (Map.Entry<String, Integer> e : inDegree.entrySet()) {
            if (e.getValue() == 0) q.add(e.getKey());
        }

        List<ModuleSpec> sorted = new ArrayList<>();
        while (!q.isEmpty()) {
            String cur = q.poll();
            sorted.add(byId.get(cur));
            for (String next : adj.get(cur)) {
                int nd = inDegree.get(next) - 1;
                inDegree.put(next, nd);
                if (nd == 0) q.add(next);
            }
        }

        if (sorted.size() != byId.size()) {
            List<String> cycleNodes = new ArrayList<>();
            for (Map.Entry<String, Integer> e : inDegree.entrySet()) {
                if (e.getValue() > 0) cycleNodes.add(e.getKey());
            }
            errors.add("Cyclic dependency detected among modules: " + cycleNodes);
        }

        return new ValidationResult(errors.isEmpty(), sorted, errors);
    }

    private static ModuleSpec parseModule(JsonObject spec, String id, ModuleBounds bounds, TerrainConstraint constraint) {
        return new ModuleSpec(id, getStr(spec, "name", id), getStr(spec, "purpose", ""), bounds,
                parseStrList(spec.get("depends_on")), parseStrList(spec.get("input_anchors")),
                parseAnchors(spec.get("output_anchors"), bounds), constraint,
                parseStrList(spec.get("acceptance_criteria")), getStr(spec, "camera_preset", "OBLIQUE_OVERVIEW"));
    }

    private static ModuleBounds parseBounds(JsonElement el, SelectionBox innerBox) {
        int sx = innerBox.sizeX() - 1, sy = innerBox.sizeY() - 1, sz = innerBox.sizeZ() - 1;
        if (el == null || !el.isJsonObject()) {
            return new ModuleBounds(0, 0, 0, sx, sy, sz);
        }
        JsonObject o = el.getAsJsonObject();
        int x1 = clamp(getInt(o, "min_x", getInt(o, "x1", 0)), 0, sx);
        int y1 = clamp(getInt(o, "min_y", getInt(o, "y1", 0)), 0, sy);
        int z1 = clamp(getInt(o, "min_z", getInt(o, "z1", 0)), 0, sz);
        int x2 = clamp(getInt(o, "max_x", getInt(o, "x2", sx)), 0, sx);
        int y2 = clamp(getInt(o, "max_y", getInt(o, "y2", sy)), 0, sy);
        int z2 = clamp(getInt(o, "max_z", getInt(o, "z2", sz)), 0, sz);
        return new ModuleBounds(Math.min(x1, x2), Math.min(y1, y2), Math.min(z1, z2),
                Math.max(x1, x2), Math.max(y1, y2), Math.max(z1, z2));
    }

    private static List<AnchorSpec> parseAnchors(JsonElement el, ModuleBounds fallbackBounds) {
        List<AnchorSpec> list = new ArrayList<>();
        if (el == null || !el.isJsonArray()) return list;
        for (JsonElement item : el.getAsJsonArray()) {
            if (!item.isJsonObject()) continue;
            JsonObject o = item.getAsJsonObject();
            String name = getStr(o, "name", "").trim();
            int x = getInt(o, "x", (fallbackBounds.minX() + fallbackBounds.maxX()) / 2);
            int y = getInt(o, "y", fallbackBounds.minY());
            int z = getInt(o, "z", (fallbackBounds.minZ() + fallbackBounds.maxZ()) / 2);
            String role = getStr(o, "role", "threshold").trim().toLowerCase(Locale.ROOT);
            String facing = getStr(o, "facing", "south").trim().toLowerCase(Locale.ROOT);
            if (!name.isEmpty()) {
                list.add(new AnchorSpec(name, x, y, z, role, facing));
            }
        }
        return list;
    }

    private static TerrainConstraint parseTerrainConstraint(JsonElement el, TerrainSnapshot.RegionStats rStats) {
        if (el == null || !el.isJsonObject()) {
            return TerrainConstraint.resolveForTerrain(null, rStats, 0, 0, 0, 0, false, true);
        }
        JsonObject o = el.getAsJsonObject();
        return TerrainConstraint.resolveForTerrain(
                getStr(o, "support_mode", ""),
                rStats,
                getInt(o, "max_cut_depth", 0),
                getInt(o, "max_fill_thickness", 0),
                getInt(o, "max_exposed_wall_height", 0),
                getInt(o, "max_exposed_wall_run", 0),
                o.has("allow_floating") && o.get("allow_floating").getAsBoolean(),
                !o.has("require_ground_access") || o.get("require_ground_access").getAsBoolean()
        );
    }

    private static List<String> parseStrList(JsonElement el) {
        List<String> out = new ArrayList<>();
        if (el == null || !el.isJsonArray()) return out;
        for (JsonElement item : el.getAsJsonArray()) {
            if (item.isJsonPrimitive()) {
                String s = item.getAsString().trim();
                if (!s.isEmpty()) out.add(s);
            }
        }
        return out;
    }

    private static String getStr(JsonObject o, String key, String def) {
        return (o.has(key) && o.get(key).isJsonPrimitive()) ? o.get(key).getAsString() : def;
    }

    private static int getInt(JsonObject o, String key, int def) {
        try {
            return (o.has(key) && o.get(key).isJsonPrimitive()) ? o.get(key).getAsInt() : def;
        } catch (Exception e) {
            return def;
        }
    }

    private static int clamp(int v, int lo, int hi) {
        return Math.max(lo, Math.min(hi, v));
    }
}
