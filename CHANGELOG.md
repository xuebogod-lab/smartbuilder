# Changelog

All notable changes to **SmartBuilder** will be documented in this file.

## [1.1.3] - 2026-12-01
### Fixed & Hardened
- **Robust JSON Extraction**: Replaced naive `lastIndexOf('}')` with a string-aware brace-depth extractor so stray trailing `}` characters or extra text after the JSON object no longer trigger `MalformedJsonException`.
- **Multi-Variable `let` Declarations**: Added support for comma-separated declarations (`let a = 1, b = 2, c = 3;`) in `VoxelScriptEngine`.
- **Decor Shorthand Fallback**: Direct furniture calls (e.g. `chest(...)`, `barrel(...)`, `furnace(...)`, `crafting_table(...)`) are now automatically routed to `BlockShape.DECOR` during follow-up edits.

## [1.1.2] - 2026-11-30
### Changed
- Simplified palette matching into two clear modes: **Survival (生存)** for easy-to-obtain Overworld survival materials and **All Blocks (全材料)** for all Vanilla building blocks.

## [1.1.0] - 2026-11-30
### Added
- **Litematica / Forgematica `.litematic` Export**: Added an **Export .litematic (导出投影)** button in the 3D Ponder preview screen that exports the planned building directly to `<gameDir>/schematics/<title>_<timestamp>.litematic` using standard Litematica v6 bit-packed NBT format (zero external dependencies, full block states preserved).

## [1.0.0] - 2026-11-30
First public release for Minecraft 1.21.1 (NeoForge).

### Highlights
- **Smart Builder Wand**: Dual Context Mode (Outer + Inner) and Solo Build Mode (`Shift + Left-Click`), non-destructive corner selection, and glowing 3D world wireframes.
- **Two-Stage VoxelForge-Inspired AI Engine**:
  - Stage 1: Sandboxed JavaScript-like `VoxelScriptEngine` supporting arrays, loops, `for-of`, custom functions, math curves, live `groundY`/`isWater`/`pillarDown`, 17 universal Minecraft block geometry types, and 24 `decor` furniture types.
  - Stage 2: RGB + texture painting matched dynamically against Vanilla, all installed Modpack blocks, or Player Inventory (`ModpackBlockMatcher`), with workstations/machines automatically filtered out of structural pools.
- **Ponder-Style 3D Interactive Preview**:
  - Orbit/pan/zoom 3D stage, height layer slicing, Whitebox/Painted toggle, Diff-Only toggle, RGB compass axes, and one-click 3D viewport screenshot attachment for multimodal AI models.
  - Persistent session across UI closes, scrollable chat box with scrollbar, 20-step Undo stack, Clear button, and fixed per-building `conversationId` with lightweight follow-up edits.
  - SSE streaming with real-time reasoning/script progress, background generation while playing, in-game chat milestone notifications, completion chime, and configurable timeout (default 1200s).
- **Standalone Blueprint Cannon**:
  - Exports exact inner-box world diff into a `Smart Blueprint` item.
  - Automatic material pulling from internal 3×3 buffer and adjacent chests/barrels, Creative Free Mode toggle, parabolic particle arcs, and **1-tick/block Turbo (High-Speed) Mode**.
- **In-Game Mod Config Screen** (NeoForge `ConfigurationScreen`) and full English + Simplified Chinese (`zh_cn`) localization.
