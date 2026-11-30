# SmartBuilder (智能建筑)

> **Minecraft 1.21.1 · NeoForge · Standalone (No Dependencies)**
>
> An AI-powered architectural design, interactive 3D Ponder-style preview, and automatic Blueprint Cannon building mod for Minecraft.
>
> 一款面向 Minecraft 1.21.1 (NeoForge) 的**完全独立** AI 建筑规划与自动建造模组：支持双圈环境/单圈独立选区、类机械动力“思索”式 3D 交互预览、两阶段自由脚本白模+全整合包色卡自动涂装、后台生成与独立蓝图大炮自动搭建。

---

## Core Features / 核心特性

### 1. Dual-Box & Solo Selection Wand / 双圈与单圈智能建筑权杖
- **Dual Context Mode (双圈环境模式)**: Select an **Outer Box** (terrain, slopes, water, trees, surrounding palette sent to AI) and an **Inner Box** (exact build volume). Foliage/trees are automatically filtered out when computing true ground heights so hillside & waterfront buildings root naturally without floating.
- **Solo Build Mode (单独建筑模式)**: Toggle via **`Shift + Left-Click`** to select only an Inner Box without sending external terrain context — ideal for standalone builds on flat ground.
- Real-time 3D glowing wireframes in-world (Cyan = Outer Context, Green = Inner Build Zone).

### 2. Two-Stage VoxelForge-Inspired AI Pipeline / 两阶段「自由脚本白模 + 全整合包色卡」管线
- **Stage 1 — Pure Geometry Whitebox (阶段一：17 种通用几何白模)**
  - Instead of rigid JSON boxes or thousands of raw coordinates, the AI writes a concise, sandboxed **VoxelScript** (supporting loops, arrays, functions, `sin`/`cos`/`noise`, and live `groundY(x, z)` / `isWater(x, z)` / `pillarDown(...)` queries).
  - Supports **17 universal Minecraft block geometry types**: full blocks, rotatable pillars, bottom/top (upside-down) stairs, bottom/top slabs, stone walls, fences, vertical/horizontal trapdoors, doors, glass, glass panes, standing/hanging lanterns, torches, flower pots, leaves, chains, carpets, and 24 `decor` furniture items (campfires, barrels, stonecutters, composters, furnaces, bookshelves, etc.).
- **Stage 2 — RGB & Texture Modpack Painting (阶段二：色彩质感涂装 + 全整合包兼容)**
  - The AI never needs to memorize modded block IDs. It simply assigns `#RRGGBB` hex colors and texture feels (`stone`, `wood`, `plaster`, `metal`, `glass`, `leaves`, `wool`) to each architectural part.
  - SmartBuilder's **ModpackBlockMatcher** dynamically scans Vanilla + **every installed Mod's building blocks** (automatically filtering out machines, containers, and non-full cubes) and matches each `(Geometry + Texture + RGB)` to the closest real blocks.
  - Instantly switch palette scope in-UI with zero extra AI calls: **All Mods (全模组) / Vanilla Only (仅原版) / Player Inventory Only (仅背包)**.

### 3. Ponder-Style 3D Preview & Background Generation / 思索式 3D 预览与后台运行
- **Interactive 3D Stage**: Left-drag to orbit, right-drag to pan, scroll to zoom, height layer slicing (`Y-`/`Y+`/`All`), Outer Context toggle, Diff-Only toggle, Whitebox/Painted toggle, and RGB compass axes (`+X East`, `+Y Up`, `+Z South`).
- **Multimodal 3D Screenshot**: One-click **Capture 3D** crops the live 3D viewport and attaches it as a PNG (`image_url`) for vision-capable models (GPT-4o, Gemini, Qwen-VL, etc.).
- **Persistent Session & Undo**: Closing the UI preserves your 3D preview, chat history, and up to 20 undo steps.
- **Background Generation**: Submit a prompt and press `ESC` to keep playing! Streaming progress displays on your ActionBar, milestone steps notify in game chat, and a chime plays when ready.
- **Lightweight Follow-Up Edits**: Each building gets a fixed `conversationId`. Only Turn 1 sends the full catalog & terrain context; subsequent detail edits send a lightweight diff prompt for faster responses and lower token usage.
- **Built-in Demo Mode**: Click **Demo** to test the full 3D preview → diff blueprint → Blueprint Cannon workflow immediately without an API key.

### 4. Diff Blueprint, Blueprint Cannon & Litematica Export / 差异蓝图、蓝图大炮与投影导出
- **Blueprint Cannon (蓝图大炮)**: Exports **only blocks inside the Inner Box that differ from the real world**, sorted bottom-to-top, into a **Smart Blueprint** item with material summary tooltips. Place into the Blueprint Cannon, supply materials in its 3×3 buffer or any **adjacent chest/barrel** (or toggle **Free Mode** in Creative), and fire — with **1-tick/block Turbo Mode (高速模式)**!
- **Litematica / Forgematica `.litematic` Export (投影文件导出)**: Click **Export .litematic (导出投影)** in the 3D preview window to export a standard `.litematic` schematic directly into `<gameDir>/schematics/`, ready to load immediately in Litematica / Forgematica with full block states preserved.

---

## Controls / 操作指南

| Action / 操作 | Function / 功能 |
| :--- | :--- |
| **`Shift + Left-Click`** (Block or Air) | Toggle **Dual Context Mode** ↔ **Solo Build Mode** (切换双圈环境 / 单独建筑模式) |
| **`Shift + Right-Click`** (Block or Air) | Toggle **Outer Box** ↔ **Inner Box** corner selection in Dual Mode (切换外圈/内圈选点) |
| **`Left-Click Block`** | Set Corner 1 without breaking block (设定角点 1，不破坏方块) |
| **`Right-Click Block`** | Set Corner 2 (设定角点 2) |
| **`Right-Click Air`** | Open 3D Ponder Preview & AI Architect GUI (打开 3D 思索预览与 AI 对话窗口) |

---

## AI Configuration / AI 接口配置

Configure directly in-game via **Mods → SmartBuilder → Config** or via the **API Config** button inside the 3D Preview screen. Any OpenAI-compatible Chat Completions API is supported:

| Provider | API Endpoint | Example Model |
| :--- | :--- | :--- |
| **DeepSeek** | `https://api.deepseek.com/v1/chat/completions` | `deepseek-chat` / `deepseek-reasoner` |
| **OpenAI** | `https://api.openai.com/v1/chat/completions` | `gpt-4o-mini` / `gpt-4o` |
| **Local Ollama** | `http://localhost:11434/v1/chat/completions` | `qwen2.5-coder:14b` (leave API Key empty) |
| **Gemini (OpenAI Compat)** | `https://generativelanguage.googleapis.com/v1beta/openai/chat/completions` | `gemini-2.0-flash` |

Config file location: `<gameDir>/config/smartbuilder-client.toml` & `smartbuilder-common.toml`.
Debug log location: `<gameDir>/logs/smartbuilder-debug.log`.

---

## Crafting Recipes / 合成配方

- **Smart Builder Wand (智能建筑权杖)**: `Stick` + `Gold Ingot` + `Diamond` (diagonal)
- **Blueprint Cannon (蓝图大炮)**: `Iron Ingots` + `Dispenser` + `Gold Ingots` + `Iron Block`

---

## Building from Source / 从源码构建

Requires **JDK 21**.

```bash
git clone <your-repo-url>
cd Smartbuilder
./gradlew build
```

The compiled mod JAR will be output to `build/libs/smartbuilder-<version>.jar`.

## License

Licensed under the [MIT License](LICENSE).
