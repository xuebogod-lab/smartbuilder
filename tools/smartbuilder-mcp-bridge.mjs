#!/usr/bin/env node
import readline from "node:readline";

const PROTOCOL_VERSION = "2025-03-26";
const SERVER_NAME = "smartbuilder";
const SERVER_VERSION = "1.3.4.7";
const MCP_URL = (process.env.SMARTBUILDER_MCP_URL || "http://127.0.0.1:25585/mcp").trim();
const MCP_TOKEN = (process.env.SMARTBUILDER_MCP_TOKEN || "").trim();

const TOOLS = [
  {
    name: "smartbuilder_status",
    description:
      "Inspect the active Minecraft SmartBuilder selection bounds, world-reference mode, accepted steps, compiled block count, and any brief submitted in-game.",
    inputSchema: { type: "object", properties: {} }
  },
  {
    name: "smartbuilder_get_guide",
    description:
      "Return the full Rhino Voxel & Site JavaScript API guide, planning tool reference, current accepted scene summary, and initial site terrain summary.",
    inputSchema: { type: "object", properties: {} }
  },
  {
    name: "smartbuilder_query",
    description:
      "Run read-only site/terrain/world/material/script/archive queries against the active Minecraft selection.",
    inputSchema: {
      type: "object",
      properties: {
        action: {
          type: "string",
          enum: [
            "site_map",
            "audit",
            "terrain",
            "world",
            "survey",
            "find_materials",
            "inspect",
            "read_script",
            "list_files",
            "read_file",
            "versions",
            "compare_version",
            "batch"
          ],
          description: "Read-only query action"
        },
        min_x: { type: "integer", description: "Optional region min X (local coordinates)" },
        max_x: { type: "integer", description: "Optional region max X" },
        min_y: { type: "integer", description: "Optional region min Y (world tool)" },
        max_y: { type: "integer", description: "Optional region max Y (world tool)" },
        min_z: { type: "integer", description: "Optional region min Z" },
        max_z: { type: "integer", description: "Optional region max Z" },
        step: { type: "integer", description: "Sampling stride for site_map (auto-fits ~41x41)" },
        include_elevation: { type: "boolean", description: "Include relative elevation grid in site_map (default true)" },
        x: { type: "integer", description: "Single block X (world tool)" },
        y: { type: "integer", description: "Single block Y (world tool)" },
        z: { type: "integer", description: "Single block Z (world tool)" },
        foot_y: { type: "integer", description: "Player foot Y (survey tool)" },
        footprint_x: { type: "integer", description: "Candidate footprint width (terrain tool)" },
        footprint_z: { type: "integer", description: "Candidate footprint depth (terrain tool)" },
        step_id: { type: "string", description: "Step ID (inspect/read_script/versions/compare_version)" },
        name: { type: "string", description: "Shared library name (read_script)" },
        file: { type: "string", description: "Staged failed script filename (read_script)" },
        shape: { type: "string", description: "Block shape filter (find_materials)" },
        query: { type: "string", description: "Material search text (find_materials)" },
        directory: { type: "string", description: "Archive directory (list_files)" },
        path: { type: "string", description: "Archive file path (read_file)" },
        offset: { type: "integer", description: "Pagination offset" },
        version: { type: "integer", description: "Historical version number (compare_version)" },
        refresh: { type: "boolean", description: "Force fresh result instead of cached read" },
        queries: { type: "array", description: "Batch of 1..5 query objects (batch action)" }
      },
      required: ["action"]
    }
  },
  {
    name: "smartbuilder_build",
    description:
      "Execute Rhino JS construction in Minecraft, compile real modpack/vanilla blocks, update the live 3D Ponder preview, and optionally return a rendered screenshot.",
    inputSchema: {
      type: "object",
      properties: {
        action: {
          type: "string",
          enum: ["build", "revise", "repaint", "edit_scene", "restore_version", "remove_step", "reorder_steps"],
          description: "Construction action (defaults to 'build')"
        },
        step: {
          type: "object",
          description: "Step metadata: {id, name?, purpose?, depends_on?, camera_preset?}"
        },
        step_id: { type: "string", description: "Existing step ID for revise/repaint/restore_version/remove_step" },
        script: { type: "string", description: "Executable Rhino ES6 JavaScript using SmartBuilder's Voxel & Site API" },
        file: { type: "string", description: "Saved script filename to patch with edits" },
        edits: { type: "array", description: "Line replacement edits: [{start_line, end_line, replace}]" },
        use: { type: "array", description: "Shared JS library names to import before script runs" },
        palette: { type: "object", description: "Semantic tag -> {color:'#RRGGBB', texture:'stone|wood|plaster|metal|glass|leaves|wool', variation?:boolean}" },
        exact: { type: "object", description: "Semantic tag -> exact block ID (e.g. 'minecraft:stone_bricks')" },
        changes: { type: "array", description: "For edit_scene: 1..5 atomic layer revisions" },
        order: { type: "array", description: "For reorder_steps: bottom-to-top list of step IDs" },
        insert_before: { type: "string", description: "Optional step ID: place newly built step beneath it" },
        insert_after: { type: "string", description: "Optional step ID: place newly built step above it" },
        dry_run: { type: "boolean", description: "Simulate without mutating scene; return overlap & anchor checks" },
        version: { type: "integer", description: "Historical version number for restore_version" },
        plan: { type: "object", description: "Optional updated plan: {title, summary, global_style, layout, shared_part_tags}" },
        capture: { type: "boolean", description: "Attach Ponder screenshot after committing (default false in MCP mode)" },
        inline_image: { type: "boolean", description: "Include base64 image in MCP response (default true)" },
        camera_preset: { type: "string", description: "Optional camera preset for post-edit capture" },
        yaw: { type: "number", description: "Optional camera yaw" },
        pitch: { type: "number", description: "Optional camera pitch" },
        zoom: { type: "number", description: "Optional camera zoom" },
        focus: { type: "object", description: "Optional camera focus: {x, y, z, radius}" }
      }
    }
  },
  {
    name: "smartbuilder_write_library",
    description:
      "Save a reusable shared JavaScript helper library that can be imported via use:[name] in smartbuilder_build.",
    inputSchema: {
      type: "object",
      properties: {
        name: { type: "string", description: "Library name (lowercase snake_case)" },
        script: { type: "string", description: "Reusable Rhino JS helper functions" }
      },
      required: ["name", "script"]
    }
  },
  {
    name: "smartbuilder_view",
    description:
      "Render 3D Ponder screenshots, orthographic voxel projections, or recall the player's attached reference image.",
    inputSchema: {
      type: "object",
      properties: {
        mode: { type: "string", enum: ["ponder", "projection", "reference", "anchor_closeups"], description: "View mode (default 'ponder')" },
        step_id: { type: "string", description: "Optional step ID to focus on" },
        anchors: { type: "array", description: "For anchor_closeups: up to 4 anchor names" },
        camera_preset: { type: "string", description: "Preset: OBLIQUE_OVERVIEW, BACK_OVERVIEW, TOP_DOWN, FULL_PANORAMA, ANCHOR_CLOSEUPS, etc." },
        cameras: { type: "array", description: "1..4 camera objects to stitch into a multi-panel grid" },
        yaw: { type: "number", description: "Orbit yaw in degrees" },
        pitch: { type: "number", description: "Orbit pitch in degrees" },
        zoom: { type: "number", description: "Zoom factor" },
        focus: { type: "object", description: "Optional local focus box: {x, y, z, radius}" },
        position: { type: "array", description: "Optional perspective camera eye [x, y, z]" },
        look_at: { type: "array", description: "Optional perspective look-at target [x, y, z]" },
        fov: { type: "number", description: "Optional perspective FOV" },
        include_terrain: { type: "boolean", description: "Include surrounding real world terrain (default true)" },
        original: { type: "boolean", description: "Show untouched original world (world-reference mode)" },
        refresh: { type: "boolean", description: "Bypass duplicate-view cache and capture fresh screenshot" },
        inline_image: { type: "boolean", description: "Include base64 image in MCP response (default true)" },
        clip_above_y: { type: "integer", description: "Cutaway clip above local Y" },
        clip_min_x: { type: "integer", description: "Cutaway clip below local X" },
        clip_max_x: { type: "integer", description: "Cutaway clip above local X" },
        clip_min_z: { type: "integer", description: "Cutaway clip below local Z" },
        clip_max_z: { type: "integer", description: "Cutaway clip above local Z" },
        faces: { type: "array", description: "For projection mode: 1..4 of south, east, north, west, top" },
        compare_reference: { type: "boolean", description: "For projection mode: place player reference beside projection" }
      }
    }
  },
  {
    name: "smartbuilder_finish",
    description:
      "Save the final accepted checkpoint, refresh the Minecraft 3D preview, and notify the player that the build is ready for blueprint/litematic export.",
    inputSchema: {
      type: "object",
      properties: {
        summary: { type: "string", description: "Summary of the completed build" },
        partial: { type: "boolean", description: "Set true only when finishing with unfinished work" },
        remaining: { type: "string", description: "Reason/details if partial is true" },
        panorama: { type: "boolean", description: "If true, capture a final panorama instead of finishing immediately (default false)" },
        plan: { type: "object", description: "Optional final plan update" }
      },
      required: ["summary"]
    }
  }
];

function send(obj) {
  process.stdout.write(JSON.stringify(obj) + "\n");
}

function offlineMessage(err) {
  const detail = err && err.message ? err.message : String(err);
  return (
    `Cannot connect to SmartBuilder local MCP server at ${MCP_URL} (${detail}).\n` +
    "Please make sure:\n" +
    "1. Minecraft is running with SmartBuilder 1.3.4.4+.\n" +
    "2. Right-click with the Master Builder Wand to select a build area.\n" +
    "3. Open SmartBuilder settings (top-right button) and switch to '模式: 本地 Agent (MCP)' on the matching port, then click Save."
  );
}

async function handleMessage(raw) {
  let msg;
  try {
    msg = JSON.parse(raw);
  } catch {
    send({ jsonrpc: "2.0", id: null, error: { code: -32700, message: "Parse error" } });
    return;
  }

  const hasId = Object.prototype.hasOwnProperty.call(msg, "id") && msg.id !== null;
  if (!hasId) {
    // Notifications (notifications/initialized, notifications/cancelled, etc.)
    return;
  }

  const id = msg.id;
  const method = msg.method || "";

  if (method === "initialize") {
    send({
      jsonrpc: "2.0",
      id,
      result: {
        protocolVersion: PROTOCOL_VERSION,
        capabilities: { tools: {} },
        serverInfo: { name: SERVER_NAME, version: SERVER_VERSION },
        instructions:
          "Use smartbuilder_status and smartbuilder_get_guide first to inspect the active Minecraft selection and Rhino Voxel API, " +
          "then freely sculpt with smartbuilder_build / smartbuilder_write_library / smartbuilder_query / smartbuilder_view, " +
          "and call smartbuilder_finish when ready."
      }
    });
    return;
  }

  if (method === "ping") {
    send({ jsonrpc: "2.0", id, result: {} });
    return;
  }

  if (method === "tools/list") {
    const controller = new AbortController();
    const timer = setTimeout(() => controller.abort(), 1500);
    const headers = { "Content-Type": "application/json", Accept: "application/json" };
    if (MCP_TOKEN) {
      headers.Authorization = `Bearer ${MCP_TOKEN}`;
    }
    try {
      const resp = await fetch(MCP_URL, {
        method: "POST",
        headers,
        body: JSON.stringify(msg),
        signal: controller.signal
      });
      if (resp.ok) {
        const live = await resp.json();
        if (live && live.result && Array.isArray(live.result.tools)) {
          send(live);
          return;
        }
      }
    } catch {
      // Offline or unreachable — fall back cleanly to static TOOLS schema
    } finally {
      clearTimeout(timer);
    }
    send({ jsonrpc: "2.0", id, result: { tools: TOOLS } });
    return;
  }

  if (method === "tools/call") {
    const headers = { "Content-Type": "application/json", Accept: "application/json" };
    if (MCP_TOKEN) {
      headers.Authorization = `Bearer ${MCP_TOKEN}`;
    }
    try {
      const resp = await fetch(MCP_URL, {
        method: "POST",
        headers,
        body: JSON.stringify(msg)
      });
      if (!resp.ok) {
        const errText = await resp.text().catch(() => "");
        send({
          jsonrpc: "2.0",
          id,
          result: {
            isError: true,
            content: [
              {
                type: "text",
                text: `SmartBuilder MCP HTTP ${resp.status}: ${errText || resp.statusText}`
              }
            ]
          }
        });
        return;
      }
      const data = await resp.json();
      data.id = id;
      send(data);
    } catch (err) {
      send({
        jsonrpc: "2.0",
        id,
        result: {
          isError: true,
          content: [{ type: "text", text: offlineMessage(err) }]
        }
      });
    }
    return;
  }

  send({ jsonrpc: "2.0", id, error: { code: -32601, message: `Method not found: ${method}` } });
}

const rl = readline.createInterface({ input: process.stdin, crlfDelay: Infinity });
rl.on("line", (line) => {
  const trimmed = line.trim();
  if (!trimmed) return;
  void handleMessage(trimmed);
});
