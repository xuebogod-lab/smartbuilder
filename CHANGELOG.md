# Changelog

All notable changes to **SmartBuilder** will be documented in this file.

## [1.2.1]

适用于 **Minecraft 1.21.1 / NeoForge 21.1.268**。

- **普通蓝图大炮**新增可滚动的缺料清单，统计相邻箱子和木桶中可取出的材料。补足一项时，该行自动消失。缺料会暂停打印并保存进度，补货后可手动继续。
- **撤销打印**恢复最近一次打印直接替换或清除的方块，跳过状态已经发生变化的位置。已消耗的材料不会退回。
- **模组配置**支持获取服务商的模型列表，并选择服务商提供的思考强度。
- **普通建造模式**支持按行删除、替换和新增现有方块表中的方块。修复 VoxelScript 数组下标赋值，改善依赖此写法的桥拱生成。
- **Ponder 预览**修复玻璃板、栅栏和石墙的连接显示，并处理无法正常接到边框的玻璃板。
- **联机升级**需要客户端和服务端一起更新，蓝图大炮使用了新的同步协议。

### English

- The standard Blueprint Cannon shows a scrollable shortage list that updates with adjacent storage. It saves progress when materials run out and resumes when the player presses Resume.
- Undo Print restores blocks directly changed by the most recent print and skips positions whose state has changed since printing. Spent materials are not refunded.
- Mod configuration can fetch provider models and select a supported reasoning effort.
- Standard-mode follow-ups can edit the existing block table. Indexed VoxelScript writes and Ponder connections for panes, fences, and walls have been fixed.
- Multiplayer clients and servers must update together.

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
