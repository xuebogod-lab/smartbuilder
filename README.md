<div align="center">

<img src="src/main/resources/smartbuilder.png" alt="SmartBuilder Logo" width="128" height="128" />

# SmartBuilder

**AI-Powered Architectural Design, Ponder-Style 3D Preview & Auto-Building Mod for Minecraft**

**English** | [简体中文](README_zh.md)

[![Minecraft](https://img.shields.io/badge/Minecraft-1.21.1-62B47A?style=flat-square)](https://www.minecraft.net/)
[![Loader](https://img.shields.io/badge/Loader-NeoForge-E27D3A?style=flat-square)](https://neoforged.net/)
[![Dependencies](https://img.shields.io/badge/Dependencies-Standalone-3B82F6?style=flat-square)]()
[![License](https://img.shields.io/badge/License-MIT-94A3B8?style=flat-square)](LICENSE)

</div>

---

## Download and install

SmartBuilder **v1.2.0** requires **Minecraft 1.21.1** and **NeoForge 21.1.268**. It runs without additional mods.

1. Download `smartbuilder-1.2.0.jar`. [Download JAR](https://github.com/xuebogod-lab/smartbuilder/releases/download/v1.2.0/smartbuilder-1.2.0.jar)
2. Put the JAR in your Minecraft instance's `mods` folder. If you are upgrading, remove the previous SmartBuilder JAR first.
3. Launch the game and [configure your AI endpoint](#ai-configuration).

[Release notes](https://github.com/xuebogod-lab/smartbuilder/releases/tag/v1.2.0)

---

## Overview

**SmartBuilder** is a completely standalone Minecraft 1.21.1 (NeoForge) mod that brings AI-assisted architectural planning directly into your world. Select a site, iterate on a live 3D Ponder-style preview with any OpenAI-compatible LLM, paint it dynamically using blocks from your current modpack, and build it automatically with the built-in **Blueprint Cannon** or export it to **Litematica / Forgematica** (`.litematic`).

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
- **Diff Blueprint & Blueprint Cannon**: Exports only inner-box blocks that differ from the real world, sorted bottom-to-top, into a **Smart Blueprint** item. Insert it into the **Blueprint Cannon**, supply blocks via its 3×3 buffer or any **adjacent chest/barrel** (or toggle **Free Mode** in Creative), and fire — complete with parabolic particle arcs and **1-tick/block Turbo Mode (20 blocks/sec)**.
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

Configure in-game via **Mods → SmartBuilder → Config** or the **API Config** button inside the 3D Preview screen. Supports any OpenAI-compatible Chat Completions endpoint:

| Provider | API Endpoint | Example Model |
| :--- | :--- | :--- |
| **DeepSeek** | `https://api.deepseek.com/v1/chat/completions` | `deepseek-chat` / `deepseek-reasoner` |
| **OpenAI** | `https://api.openai.com/v1/chat/completions` | `gpt-4o-mini` / `gpt-4o` |
| **Local Ollama** | `http://localhost:11434/v1/chat/completions` | `qwen2.5-coder:14b` *(API Key optional)* |
| **Gemini (OpenAI Compat)** | `https://generativelanguage.googleapis.com/v1beta/openai/chat/completions` | `gemini-2.0-flash` |

- Config files: `<gameDir>/config/smartbuilder-client.toml` & `smartbuilder-common.toml`
- Debug log: `<gameDir>/logs/smartbuilder-debug.log`
- Exported schematics: `<gameDir>/schematics/*.litematic`

---

## Crafting Recipes

- **Smart Builder Wand**: `Stick` + `Gold Ingot` + `Diamond` *(diagonal)*
- **Blueprint Cannon**: `Iron Ingots` + `Dispenser` + `Gold Ingots` + `Iron Block`

---

## Building from Source

Requires **JDK 21**.

```bash
git clone https://github.com/xuebogod-lab/smartbuilder.git
cd smartbuilder
./gradlew build
```

The built JAR will be located at `build/libs/smartbuilder-<version>.jar`.

## License

This project is licensed under the [MIT License](LICENSE).
