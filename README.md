<div align="center">

<img src="src/main/resources/smartbuilder.png" alt="SmartBuilder Logo" width="128" height="128" />

# SmartBuilder

**AI-Powered Architectural Design, Ponder-Style 3D Preview & Auto-Building Mod for Minecraft**

**English** | [简体中文](README_zh.md)

[![Minecraft](https://img.shields.io/badge/Minecraft-1.20.1%20%7C%201.21.1-62B47A?style=flat-square)](https://www.minecraft.net/)
[![Loader](https://img.shields.io/badge/Loader-Forge%20%7C%20NeoForge-E27D3A?style=flat-square)](https://neoforged.net/)
[![Dependencies](https://img.shields.io/badge/Dependencies-Standalone-3B82F6?style=flat-square)]()
[![License](https://img.shields.io/badge/License-MIT-94A3B8?style=flat-square)](LICENSE)

</div>

---

## Download and install

SmartBuilder **v1.3.2** supports **Minecraft 1.20.1 / Forge 47.3.7+ (Java 17)** and **Minecraft 1.21.1 / NeoForge 21.1.268 (Java 21)**. Install only the jar matching your game and loader. No additional mods are required.

1. Download the JAR matching your loader:
   - NeoForge 1.21.1: [smartbuilder-neoforge-1.21.1-1.3.2.jar](https://github.com/xuebogod-lab/smartbuilder/releases/download/v1.3.2/smartbuilder-neoforge-1.21.1-1.3.2.jar)
   - Forge 1.20.1: [smartbuilder-forge-1.20.1-1.3.2.jar](https://github.com/xuebogod-lab/smartbuilder/releases/download/v1.3.2/smartbuilder-forge-1.20.1-1.3.2.jar)
2. Put the JAR in your Minecraft instance's `mods` folder. If you are upgrading, remove the previous SmartBuilder JAR first.
3. Launch the game and [configure your AI endpoint](#ai-configuration). For multiplayer, update both the client and the server to v1.3.2.

[Release notes](https://github.com/xuebogod-lab/smartbuilder/releases/tag/v1.3.2)

---

## Overview

**SmartBuilder** is a completely standalone Minecraft mod for Forge and NeoForge that brings AI-assisted architectural planning directly into your world. Select a site, iterate on a live 3D Ponder-style preview with any OpenAI-compatible LLM, paint it dynamically using blocks from your current modpack, and build it automatically with the built-in **Blueprint Cannon** or export it to **Litematica / Forgematica** (`.litematic`).

---

## Features

### 1. Dual-Context & Solo Selection Wand
- **Dual Context Mode** *(default)*: Select an **Outer Box** (terrain heightmap, slopes, water, trees, and surrounding block palette sent to AI) and an **Inner Box** (strict build envelope). Foliage and tree canopies are automatically filtered out when detecting solid ground so hillside and waterfront builds root cleanly without floating.
- **Solo Build Mode**: Toggle via **`Shift + Left-Click`** to select only an Inner Box without sending surrounding environment context — ideal for standalone builds on flat ground.
- In-world 3D wireframe overlays (**Cyan** = Outer Context, **Green** = Inner Build Zone).

### 2. Two-Stage VoxelForge-Inspired AI Pipeline
- **Stage 1 — Procedural Geometry Whitebox (17 Universal Block Shapes)**
  - Rather than rigid JSON box templates or thousands of raw coordinates, the AI writes a concise, sandboxed **VoxelScript** (supporting loops, arrays, `for-of`, functions, `sin`/`cos`/`noise`, and live `groundY(x, z)`, `isWater(x, z)`, `pillarDown(...)` queries).
  - Supports **17 universal Minecraft architectural geometry types**: full blocks, rotatable pillars, bottom/top (upside-down) stairs, bottom/top slabs, stone walls, fences, vertical/horizontal trapdoors, doors, glass, glass panes, standing/hanging lanterns, torches, flower pots, leaves, chains, carpets, and 24 `decor` furniture pieces (campfires, barrels, stonecutters, composters, furnaces, bookshelves, etc.).
- **Stage 2 — RGB & Texture Modpack Painting (Universal Modpack Compatibility)**
  - The AI never needs to know modded block IDs. It assigns `#RRGGBB` hex colors and texture feels (`stone`, `wood`, `plaster`, `metal`, `glass`, `leaves`, `wool`) to each architectural part.
  - SmartBuilder's **ModpackBlockMatcher** scans Vanilla + **all installed Modpack building blocks** (automatically excluding machines, containers, and non-full cubes) and matches each `(Geometry + Texture + RGB)` to the closest real blocks.
  - The standard wand can switch between **Survival**, **All Vanilla**, and **Modpack** palettes without another AI call.

### 3. Ponder-Style 3D Preview & Background Generation
- **Interactive 3D Stage**: Left-drag to orbit, right-drag to pan, scroll to zoom, height layer slicing (`Y-` / `Y+` / `All`), Outer Context toggle, Diff-Only toggle, Whitebox/Painted toggle, and RGB compass axes (`+X East`, `+Y Up`, `+Z South`).
- **Multimodal 3D Screenshot**: One-click **Capture 3D** crops the live 3D viewport and attaches it (`image_url`) for vision-capable models (GPT-4o, Gemini, Qwen-VL, etc.).
- **Background Generation**: Submit a prompt and press `ESC` to keep playing! Live SSE streaming progress displays on your ActionBar, milestone notifications appear in game chat, and a chime plays upon completion.
- **Persistent Session & Undo**: Closing the GUI preserves your 3D preview, scrollable chat history, fixed per-building `conversationId`, lightweight follow-up edits, and a 20-step Undo stack.

### 4. Standalone Blueprint Cannon & `.litematic` Export
- **Diff Blueprint & Blueprint Cannon**: Exports only inner-box blocks that differ from the real world, sorted bottom-to-top, into a **Smart Blueprint** item. Insert it into a **Blueprint Cannon** to see a scrollable shortage list that updates with stock in **adjacent chests and barrels**. If supplies run out, the cannon saves its progress and waits for you to resume printing. **Undo Print** restores blocks directly changed by the most recent print and skips positions whose state has since changed. The separate Creative Blueprint Cannon prints without materials.
- **Litematica / Forgematica Export**: Click **Export .litematic** to save a standard `.litematic` schematic directly to `<gameDir>/schematics/` with full block states preserved (no external dependencies required).

---

## Controls

| Input | Action |
| :--- | :--- |
| **`Shift + Left-Click`** *(Block or Air)* | Toggle **Dual Context Mode** ↔ **Solo Build Mode** |
| **`Shift + Right-Click`** *(Block or Air)* | Toggle **Outer Box** ↔ **Inner Box** corner selection *(Dual Mode)* |
| **`Left-Click Block`** | Set Corner 1 *(non-destructive)* |
| **`Right-Click Block`** | Set Corner 2 |
| **`Right-Click Air`** | Open 3D Ponder Preview & AI Architect GUI |

---

## Master Architect Agent

1. Hold the **Master Builder Wand** and press **Shift + Right-Click** on a block to set the site center, or in the air to use your feet position.
2. Right-click to open the bounds screen, set the distances in all six directions, then choose **Confirm Bounds & Render 3D**.
3. In the preview, describe the whole project in one prompt. The Agent reads the terrain, plans the site and builds one step at a time within the shared selection. It can use measured connection points from earlier steps to line up paths, stairs and entrances.
4. Review the generated blueprint in Ponder. To continue later, reopen the same selection in the same world and dimension, then describe the change you want. The Agent can inspect and revise individual steps using the saved scripts, palettes, actual blocks, connection points and captures.

The Agent runs procedural scripts with Rhino and matches shapes to real block states. It picks a palette for each part from natural blocks, blocks acquired in survival, all vanilla blocks, or the installed modpack. The preview zooms around the cursor. With a vision-capable model, keep the 3D preview open for automated **1920 × 1200** Ponder captures. If a review or revision cannot finish, the Agent keeps the last usable build and records the remaining issues. Unreachable AI endpoints can be retried up to ten times.

Editable projects are stored in `<gameDir>/smartbuilder/projects/`. Individual runs log scripts, captures and API calls to `<gameDir>/smartbuilder/work/<task-id>/`. Look for `accepted-scene.json` to inspect the final blueprint data, `call-*.json` and `turn-*-result.txt` to review individual steps, and `api-calls.json` for timings and token usage.

---

## AI Configuration

Configure an OpenAI-compatible provider via **Mods → SmartBuilder → Config → AI Client Settings → Model Settings**, or use **API Config** in the 3D preview. Fetch the provider’s model list and select a reasoning effort when the provider reports supported options.

- Config files: `<gameDir>/config/smartbuilder-client.toml` & `smartbuilder-common.toml`
- Debug log: `<gameDir>/logs/smartbuilder-debug.log`
- Agent data lives in `<gameDir>/smartbuilder/projects/` for editable projects and `<gameDir>/smartbuilder/work/<task-id>/` for task files.
- Exported schematics: `<gameDir>/schematics/*.litematic`

---

## Crafting Recipes

- **Smart Builder Wand**: `Stick` + `Gold Ingot` + `Diamond` *(diagonal)*
- **Blueprint Cannon**: `Iron Ingots` + `Dispenser` + `Gold Ingots` + `Iron Block`

---

## Building from Source

```bash
git clone https://github.com/xuebogod-lab/smartbuilder.git
cd smartbuilder
./gradlew dualBuild
```

Use JDK 21 with a Java 17 toolchain available. Both installable jars are written to `build/dual/`. The Forge jar in `forge1201/build/devlibs/` is for development only.

## License

This project is licensed under the [MIT License](LICENSE).
