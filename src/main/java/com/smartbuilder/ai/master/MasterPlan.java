package com.smartbuilder.ai.master;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.smartbuilder.ai.BlueprintDslCompiler;
import com.smartbuilder.data.SelectionBox;
import net.minecraft.core.BlockPos;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Master Architect plan header, step metadata, bounds, and connection anchors.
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

    /**
     * Parses a MasterPlan header JSON object (title, summary, global_style, shared_part_tags).
     */
    public static MasterPlan parse(String rawResponse, int planVersion) {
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

        return new MasterPlan(planVersion, title, summary, globalStyle, sharedTags, List.of());
    }

    private static ModuleSpec parseModule(JsonObject spec, String id, ModuleBounds bounds, TerrainConstraint constraint) {
        return new ModuleSpec(id, getStr(spec, "name", id), getStr(spec, "purpose", ""), bounds,
                parseStrList(spec.get("depends_on")), parseStrList(spec.get("input_anchors")),
                parseAnchors(spec.get("output_anchors"), bounds), constraint,
                parseStrList(spec.get("acceptance_criteria")), getStr(spec, "camera_preset", "OBLIQUE_OVERVIEW"));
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
}
