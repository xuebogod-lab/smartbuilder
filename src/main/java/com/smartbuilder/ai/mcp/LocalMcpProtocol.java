package com.smartbuilder.ai.mcp;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.smartbuilder.ai.master.MasterArchitectOrchestrator;
import org.jetbrains.annotations.Nullable;

import java.util.List;
import java.util.Set;

/**
 * Pure JSON-RPC 2.0 + MCP (2025-03-26) protocol handler for SmartBuilder's local tool server.
 */
public final class LocalMcpProtocol {
    public static final String PROTOCOL_VERSION = "2025-03-26";
    public static final String SERVER_NAME = "smartbuilder";
    public static final String SERVER_VERSION = "1.3.4.7";

    private static final Gson GSON = new GsonBuilder().disableHtmlEscaping().create();

    private final LocalMcpSessionBridge bridge;

    public LocalMcpProtocol(LocalMcpSessionBridge bridge) {
        this.bridge = bridge;
    }

    public record HttpOutcome(int statusCode, @Nullable String jsonBody) {
        public static HttpOutcome accepted() {
            return new HttpOutcome(202, null);
        }

        public static HttpOutcome json(int statusCode, JsonObject body) {
            return new HttpOutcome(statusCode, GSON.toJson(body));
        }
    }

    public HttpOutcome handle(String rawBody) {
        JsonObject req;
        try {
            JsonElement parsed = JsonParser.parseString(rawBody == null ? "" : rawBody);
            if (!parsed.isJsonObject()) {
                return HttpOutcome.json(200, errorResponse(null, -32600, "Invalid Request: expected JSON object"));
            }
            req = parsed.getAsJsonObject();
        } catch (RuntimeException e) {
            return HttpOutcome.json(200, errorResponse(null, -32700, "Parse error: " + e.getMessage()));
        }

        JsonElement id = req.has("id") ? req.get("id") : null;
        String method = req.has("method") && req.get("method").isJsonPrimitive()
                ? req.get("method").getAsString() : "";
        JsonObject params = req.has("params") && req.get("params").isJsonObject()
                ? req.getAsJsonObject("params") : new JsonObject();

        // Notifications have no id and receive 202 Accepted
        if (id == null || id.isJsonNull()) {
            return HttpOutcome.accepted();
        }

        return switch (method) {
            case "initialize" -> {
                JsonObject result = new JsonObject();
                result.addProperty("protocolVersion", PROTOCOL_VERSION);
                JsonObject caps = new JsonObject();
                caps.add("tools", new JsonObject());
                result.add("capabilities", caps);
                JsonObject info = new JsonObject();
                info.addProperty("name", SERVER_NAME);
                info.addProperty("version", SERVER_VERSION);
                result.add("serverInfo", info);
                result.addProperty("instructions",
                        "Use smartbuilder_status and smartbuilder_get_guide first to inspect the active Minecraft selection and Rhino Voxel API, "
                                + "then freely sculpt with smartbuilder_build / smartbuilder_write_library / smartbuilder_query / smartbuilder_view, "
                                + "and call smartbuilder_finish when ready.");
                yield HttpOutcome.json(200, okResponse(id, result));
            }
            case "ping" -> HttpOutcome.json(200, okResponse(id, new JsonObject()));
            case "tools/list" -> {
                JsonObject result = new JsonObject();
                result.add("tools", buildToolDefinitions());
                yield HttpOutcome.json(200, okResponse(id, result));
            }
            case "tools/call" -> {
                String name = params.has("name") && params.get("name").isJsonPrimitive()
                        ? params.get("name").getAsString() : "";
                JsonObject args = params.has("arguments") && params.get("arguments").isJsonObject()
                        ? params.getAsJsonObject("arguments") : new JsonObject();
                yield HttpOutcome.json(200, okResponse(id, handleToolCall(name, args)));
            }
            default -> HttpOutcome.json(200, errorResponse(id, -32601, "Method not found: " + method));
        };
    }

    private JsonObject handleToolCall(String name, JsonObject rawArgs) {
        JsonObject args = McpJson.sanitizeObject(rawArgs);
        try {
            switch (name) {
                case "smartbuilder_status" -> {
                    return textToolResult(GSON.toJson(bridge.getStatusJson()), false);
                }
                case "smartbuilder_get_guide" -> {
                    return textToolResult(bridge.getGuideText(), false);
                }
                case "smartbuilder_query" -> {
                    JsonObject action = args.deepCopy();
                    String sub = McpJson.optString(action, "action", "");
                    if (!Set.of("terrain", "world", "survey", "find_materials", "inspect",
                            "read_script", "list_files", "read_file", "versions", "compare_version",
                            "site_map", "audit", "batch").contains(sub)) {
                        return textToolResult("Invalid query action '" + sub
                                + "'. Use one of: site_map, audit, terrain, world, survey, find_materials, inspect, read_script, list_files, read_file, versions, compare_version, batch.", true);
                    }
                    return formatStepResult(bridge.executeTool(action));
                }
                case "smartbuilder_build" -> {
                    JsonObject action = args.deepCopy();
                    String sub = McpJson.optString(action, "action", "build");
                    if (!Set.of("build", "revise", "repaint", "edit_scene", "restore_version",
                            "remove_step", "reorder_steps").contains(sub)) {
                        return textToolResult("Invalid build action '" + sub
                                + "'. Use one of: build, revise, repaint, edit_scene, restore_version, remove_step, reorder_steps.", true);
                    }
                    action.addProperty("action", sub);
                    return formatStepResult(bridge.executeTool(action));
                }
                case "smartbuilder_write_library" -> {
                    JsonObject action = args.deepCopy();
                    action.addProperty("action", "write_library");
                    return formatStepResult(bridge.executeTool(action));
                }
                case "smartbuilder_view" -> {
                    JsonObject action = args.deepCopy();
                    String mode = McpJson.optString(action, "mode", "ponder").toLowerCase();
                    String preset = McpJson.optString(action, "camera_preset", "").toUpperCase();
                    action.remove("mode");
                    if ("projection".equals(mode)) {
                        action.addProperty("action", "projection");
                    } else if ("reference".equals(mode)) {
                        action.addProperty("action", "reference");
                    } else if ("anchor_closeups".equals(mode) || "ANCHOR_CLOSEUPS".equals(preset)) {
                        action.addProperty("action", "anchor_closeups");
                    } else {
                        action.addProperty("action", "view");
                    }
                    return formatStepResult(bridge.executeTool(action));
                }
                case "smartbuilder_finish" -> {
                    JsonObject action = args.deepCopy();
                    action.addProperty("action", "finish");
                    if (!action.has("panorama")) {
                        action.addProperty("panorama", false);
                    }
                    return formatStepResult(bridge.executeTool(action));
                }
                default -> {
                    return textToolResult("Unknown tool: " + name, true);
                }
            }
        } catch (RuntimeException e) {
            return textToolResult("Error executing " + name + ": " + (e.getMessage() == null ? e.toString() : e.getMessage()), true);
        }
    }

    private static JsonObject formatStepResult(MasterArchitectOrchestrator.ToolStepResult res) {
        JsonArray content = new JsonArray();
        JsonObject textPart = new JsonObject();
        textPart.addProperty("type", "text");
        StringBuilder sb = new StringBuilder(res.receipt());
        if (res.finished()) {
            sb.append("\n[status=finished, sceneVersion=").append(res.sceneVersion())
                    .append(", blocks=").append(res.totalBlocks()).append("]");
        } else {
            sb.append("\n[sceneVersion=").append(res.sceneVersion())
                    .append(", acceptedSteps=").append(res.acceptedSteps())
                    .append(", blocks=").append(res.totalBlocks()).append("]");
        }
        textPart.addProperty("text", sb.toString());
        content.add(textPart);

        if (res.imageBase64() != null && !res.imageBase64().isBlank()) {
            JsonObject imgPart = new JsonObject();
            imgPart.addProperty("type", "image");
            imgPart.addProperty("data", res.imageBase64());
            imgPart.addProperty("mimeType", res.imageBase64().startsWith("/9j/") ? "image/jpeg" : "image/png");
            content.add(imgPart);
        }

        JsonObject result = new JsonObject();
        result.add("content", content);
        result.addProperty("isError", !res.ok());
        return result;
    }

    private static JsonObject textToolResult(String text, boolean isError) {
        JsonArray content = new JsonArray();
        JsonObject part = new JsonObject();
        part.addProperty("type", "text");
        part.addProperty("text", text);
        content.add(part);
        JsonObject result = new JsonObject();
        result.add("content", content);
        result.addProperty("isError", isError);
        return result;
    }

    private static JsonObject okResponse(JsonElement id, JsonObject result) {
        JsonObject resp = new JsonObject();
        resp.addProperty("jsonrpc", "2.0");
        resp.add("id", id);
        resp.add("result", result);
        return resp;
    }

    private static JsonObject errorResponse(@Nullable JsonElement id, int code, String message) {
        JsonObject err = new JsonObject();
        err.addProperty("code", code);
        err.addProperty("message", message);
        JsonObject resp = new JsonObject();
        resp.addProperty("jsonrpc", "2.0");
        if (id != null) resp.add("id", id);
        resp.add("error", err);
        return resp;
    }

    private static String optString(JsonObject obj, String key, String fallback) {
        if (obj.has(key) && obj.get(key).isJsonPrimitive()) {
            String s = obj.get(key).getAsString().trim();
            return s.isEmpty() ? fallback : s;
        }
        return fallback;
    }

    public static JsonArray buildToolDefinitions() {
        JsonArray tools = new JsonArray();

        tools.add(tool("smartbuilder_status",
                "Inspect the active Minecraft SmartBuilder selection bounds, world-reference mode, accepted steps, compiled block count, and any brief submitted in-game.",
                schema(new JsonObject(), List.of())));

        tools.add(tool("smartbuilder_get_guide",
                "Return the full Rhino Voxel & Site JavaScript API guide, planning tool reference, current accepted scene summary, and initial site terrain summary.",
                schema(new JsonObject(), List.of())));

        JsonObject queryProps = new JsonObject();
        queryProps.add("action", enumProp("Read-only query action",
                List.of("site_map", "audit", "terrain", "world", "survey", "find_materials", "inspect",
                        "read_script", "list_files", "read_file", "versions", "compare_version", "batch")));
        queryProps.add("min_x", intProp("Optional region min X (local coordinates)"));
        queryProps.add("max_x", intProp("Optional region max X"));
        queryProps.add("min_y", intProp("Optional region min Y (world tool)"));
        queryProps.add("max_y", intProp("Optional region max Y (world tool)"));
        queryProps.add("min_z", intProp("Optional region min Z"));
        queryProps.add("max_z", intProp("Optional region max Z"));
        queryProps.add("step", intProp("Sampling stride for site_map (auto-fits ~41x41 when omitted)"));
        queryProps.add("include_elevation", boolProp("Include relative elevation grid in site_map (default true)"));
        queryProps.add("x", intProp("Single block X (world tool)"));
        queryProps.add("y", intProp("Single block Y (world tool)"));
        queryProps.add("z", intProp("Single block Z (world tool)"));
        queryProps.add("foot_y", intProp("Player foot Y (survey tool)"));
        queryProps.add("footprint_x", intProp("Candidate footprint width (terrain tool)"));
        queryProps.add("footprint_z", intProp("Candidate footprint depth (terrain tool)"));
        queryProps.add("step_id", strProp("Step ID (inspect/read_script/versions/compare_version)"));
        queryProps.add("name", strProp("Shared library name (read_script)"));
        queryProps.add("file", strProp("Staged failed script filename (read_script)"));
        queryProps.add("shape", strProp("Block shape filter (find_materials)"));
        queryProps.add("query", strProp("Material search text (find_materials)"));
        queryProps.add("directory", strProp("Archive directory (list_files)"));
        queryProps.add("path", strProp("Archive file path (read_file)"));
        queryProps.add("offset", intProp("Pagination offset"));
        queryProps.add("version", intProp("Historical version number (compare_version)"));
        queryProps.add("refresh", boolProp("Force fresh result instead of cached read"));
        queryProps.add("queries", arrOf("Batch of 1..5 query objects (batch action)", objProp("Query object with 'action' and tool parameters")));
        tools.add(tool("smartbuilder_query",
                "Run read-only site_map, audit, terrain, world, survey, material, script, or archive queries against the active Minecraft selection.",
                schema(queryProps, List.of("action"))));

        JsonObject buildProps = new JsonObject();
        buildProps.add("action", enumProp("Construction action (defaults to 'build')",
                List.of("build", "revise", "repaint", "edit_scene", "restore_version", "remove_step", "reorder_steps")));
        JsonObject stepSchemaProps = new JsonObject();
        stepSchemaProps.add("id", strProp("Unique lowercase snake_case step ID"));
        stepSchemaProps.add("purpose", strProp("Brief description of what this step builds"));
        stepSchemaProps.add("depends_on", arrOf("Upstream step IDs", strProp("Step ID")));
        stepSchemaProps.add("camera_preset", strProp("Default camera preset"));
        buildProps.add("step", objWithProps("Step metadata for build", stepSchemaProps));
        buildProps.add("step_id", strProp("Existing step ID for revise/repaint/restore_version/remove_step"));
        buildProps.add("script", strProp("Executable Rhino ES6 JavaScript using SmartBuilder's Voxel & Site API"));
        buildProps.add("file", strProp("Saved script filename to patch with edits"));
        JsonObject editItemProps = new JsonObject();
        editItemProps.add("start_line", intProp("1-based inclusive start line"));
        editItemProps.add("end_line", intProp("1-based inclusive end line"));
        editItemProps.add("replace", strProp("Replacement text"));
        buildProps.add("edits", arrOf("Line replacement edits", objWithProps("Line edit hunk", editItemProps)));
        buildProps.add("use", arrOf("Shared JS library names to import before script runs", strProp("Library name")));
        buildProps.add("palette", objProp("Semantic tag -> {color:'#RRGGBB', texture:'stone|wood|plaster|metal|glass|leaves|wool', variation?:boolean}"));
        buildProps.add("exact", objProp("Semantic tag -> exact block ID (e.g. 'minecraft:stone_bricks')"));
        JsonObject changeItemProps = new JsonObject();
        changeItemProps.add("step_id", strProp("Accepted step ID to revise"));
        changeItemProps.add("script", strProp("Replacement Rhino JS script"));
        changeItemProps.add("file", strProp("Saved script filename to patch"));
        changeItemProps.add("edits", arrOf("Line edits", objWithProps("Line edit hunk", editItemProps)));
        changeItemProps.add("use", arrOf("Shared JS libraries", strProp("Library name")));
        changeItemProps.add("palette", objProp("Optional palette updates"));
        changeItemProps.add("exact", objProp("Optional exact block pins"));
        buildProps.add("changes", arrOf("For edit_scene: 1..5 atomic layer revisions", objWithProps("Atomic layer revision", changeItemProps)));
        buildProps.add("order", arrOf("For reorder_steps: bottom-to-top list of step IDs", strProp("Step ID")));
        buildProps.add("insert_before", strProp("Optional step ID: place newly built step immediately beneath it"));
        buildProps.add("insert_after", strProp("Optional step ID: place newly built step immediately above it"));
        buildProps.add("dry_run", boolProp("Test script without mutating the scene; returns Overlap check, Anchor check, bounds, and material report"));
        buildProps.add("version", intProp("Historical version number for restore_version"));
        buildProps.add("plan", objProp("Optional updated plan: {title, summary, global_style, layout, shared_part_tags}"));
        buildProps.add("capture", boolProp("Attach Ponder screenshot after committing (default false in MCP mode)"));
        buildProps.add("inline_image", boolProp("Include base64 image in MCP response (default true; false saves to disk path only)"));
        buildProps.add("camera_preset", strProp("Optional camera preset for post-edit capture"));
        buildProps.add("yaw", numProp("Optional camera yaw"));
        buildProps.add("pitch", numProp("Optional camera pitch"));
        buildProps.add("zoom", numProp("Optional camera zoom"));
        buildProps.add("focus", objProp("Optional camera focus: {x, y, z, radius}"));
        tools.add(tool("smartbuilder_build",
                "Execute Rhino JS construction in Minecraft, compile real modpack/vanilla blocks, audit overlaps/anchors, manage layer order, and update the live 3D Ponder preview.",
                schema(buildProps, List.of())));

        JsonObject libProps = new JsonObject();
        libProps.add("name", strProp("Library name (lowercase snake_case)"));
        libProps.add("script", strProp("Reusable Rhino JS helper functions"));
        tools.add(tool("smartbuilder_write_library",
                "Save a reusable shared JavaScript helper library that can be imported via use:[name] in smartbuilder_build.",
                schema(libProps, List.of("name", "script"))));

        JsonObject viewProps = new JsonObject();
        viewProps.add("mode", enumProp("View mode (default 'ponder')", List.of("ponder", "projection", "reference", "anchor_closeups")));
        viewProps.add("step_id", strProp("Optional step ID to focus on"));
        viewProps.add("anchors", arrOf("For anchor_closeups: up to 4 anchor names (defaults to flagged anchors first)", strProp("Anchor name")));
        viewProps.add("camera_preset", strProp("Preset: OBLIQUE_OVERVIEW, BACK_OVERVIEW, TOP_DOWN, FULL_PANORAMA, ANCHOR_CLOSEUPS, etc."));
        JsonObject camItemProps = new JsonObject();
        camItemProps.add("step_id", strProp("Optional step ID"));
        camItemProps.add("camera_preset", strProp("Optional preset"));
        camItemProps.add("yaw", numProp("Orbit yaw in degrees"));
        camItemProps.add("pitch", numProp("Orbit pitch in degrees"));
        camItemProps.add("zoom", numProp("Zoom factor"));
        camItemProps.add("focus", objProp("Optional focus: {x, y, z, radius}"));
        camItemProps.add("position", arrOf("Eye [x, y, z]", numProp("Coordinate")));
        camItemProps.add("look_at", arrOf("Target [x, y, z]", numProp("Coordinate")));
        camItemProps.add("fov", numProp("FOV in degrees"));
        camItemProps.add("include_terrain", boolProp("Include surrounding world terrain"));
        camItemProps.add("original", boolProp("Show untouched original world"));
        viewProps.add("cameras", arrOf("1..4 camera objects to stitch into a multi-panel grid", objWithProps("Camera spec", camItemProps)));
        viewProps.add("yaw", numProp("Orbit yaw in degrees"));
        viewProps.add("pitch", numProp("Orbit pitch in degrees"));
        viewProps.add("zoom", numProp("Zoom factor"));
        viewProps.add("focus", objProp("Optional local focus box: {x, y, z, radius}"));
        viewProps.add("position", arrOf("Optional perspective camera eye [x, y, z]", numProp("Coordinate")));
        viewProps.add("look_at", arrOf("Optional perspective look-at target [x, y, z]", numProp("Coordinate")));
        viewProps.add("fov", numProp("Optional perspective FOV"));
        viewProps.add("include_terrain", boolProp("Include surrounding real world terrain (default true)"));
        viewProps.add("original", boolProp("Show untouched original world (world-reference mode)"));
        viewProps.add("refresh", boolProp("Bypass duplicate-view cache and capture fresh screenshot"));
        viewProps.add("inline_image", boolProp("Include base64 image in MCP response (default true; false saves to disk path only)"));
        viewProps.add("clip_above_y", intProp("Cutaway clip above local Y"));
        viewProps.add("clip_min_x", intProp("Cutaway clip below local X"));
        viewProps.add("clip_max_x", intProp("Cutaway clip above local X"));
        viewProps.add("clip_min_z", intProp("Cutaway clip below local Z"));
        viewProps.add("clip_max_z", intProp("Cutaway clip above local Z"));
        viewProps.add("faces", arrOf("For projection mode: 1..4 of south, east, north, west, top", strProp("Face name")));
        viewProps.add("compare_reference", boolProp("For projection mode: place player reference beside projection"));
        tools.add(tool("smartbuilder_view",
                "Render 3D Ponder screenshots, eye-level anchor closeups, orthographic voxel projections, or recall the player's attached reference image.",
                schema(viewProps, List.of())));

        JsonObject finishProps = new JsonObject();
        finishProps.add("summary", strProp("Summary of the completed build"));
        finishProps.add("partial", boolProp("Set true only when finishing with unfinished work"));
        finishProps.add("remaining", strProp("Reason/details if partial is true"));
        finishProps.add("panorama", boolProp("If true, capture a final panorama instead of finishing immediately (default false)"));
        finishProps.add("plan", objProp("Optional final plan update"));
        tools.add(tool("smartbuilder_finish",
                "Save the final accepted checkpoint, refresh the Minecraft 3D preview, and notify the player that the build is ready for blueprint/litematic export.",
                schema(finishProps, List.of("summary"))));

        return tools;
    }

    private static JsonObject tool(String name, String description, JsonObject inputSchema) {
        JsonObject t = new JsonObject();
        t.addProperty("name", name);
        t.addProperty("description", description);
        t.add("inputSchema", inputSchema);
        return t;
    }

    private static JsonObject schema(JsonObject properties, List<String> required) {
        JsonObject s = new JsonObject();
        s.addProperty("type", "object");
        s.add("properties", properties);
        if (!required.isEmpty()) {
            JsonArray req = new JsonArray();
            for (String r : required) req.add(r);
            s.add("required", req);
        }
        return s;
    }

    private static JsonObject strProp(String desc) {
        JsonObject o = new JsonObject();
        o.addProperty("type", "string");
        o.addProperty("description", desc);
        return o;
    }

    private static JsonObject intProp(String desc) {
        JsonObject o = new JsonObject();
        o.addProperty("type", "integer");
        o.addProperty("description", desc);
        return o;
    }

    private static JsonObject numProp(String desc) {
        JsonObject o = new JsonObject();
        o.addProperty("type", "number");
        o.addProperty("description", desc);
        return o;
    }

    private static JsonObject boolProp(String desc) {
        JsonObject o = new JsonObject();
        o.addProperty("type", "boolean");
        o.addProperty("description", desc);
        return o;
    }

    private static JsonObject objProp(String desc) {
        JsonObject o = new JsonObject();
        o.addProperty("type", "object");
        o.addProperty("description", desc);
        return o;
    }

    private static JsonObject objWithProps(String desc, JsonObject properties) {
        JsonObject o = objProp(desc);
        o.add("properties", properties);
        return o;
    }

    private static JsonObject arrProp(String desc) {
        JsonObject o = new JsonObject();
        o.addProperty("type", "array");
        o.addProperty("description", desc);
        return o;
    }

    private static JsonObject arrOf(String desc, JsonObject items) {
        JsonObject o = arrProp(desc);
        o.add("items", items);
        return o;
    }

    private static JsonObject enumProp(String desc, List<String> values) {
        JsonObject o = strProp(desc);
        JsonArray arr = new JsonArray();
        for (String v : values) arr.add(v);
        o.add("enum", arr);
        return o;
    }
}
