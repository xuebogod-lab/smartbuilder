# Changelog

All notable changes to **SmartBuilder** will be documented in this file.

## [1.3.2] - 2026-12-17

同时支持 **Minecraft 1.20.1 / Forge 47.3.7+（Java 17）** 与 **Minecraft 1.21.1 / NeoForge 21.1.268（Java 21）**。请只安装对应版本的一个 JAR：`smartbuilder-forge-1.20.1-1.3.2.jar` 或 `smartbuilder-neoforge-1.21.1-1.3.2.jar`。

### 双加载器支持、架构加固与稳定性更新

- **Forge 1.20.1 + NeoForge 1.21.1 双端支持**：基于共享源码构建双端发行包，Forge 1.20.1 最低版本要求下调至 **Forge 47.3.7+**（兼容主流 1.20.1 整合包）。
- **大师模式视觉审查与重试优化**：新增正交视图投影审查、参考图对照与批量机位截图；限流请求支持原地退避重试并压缩 Ponder 上传截图。
- **联机安全与解压保护**：蓝图数据解压加入 32 MiB 字节上限及调色板/变更数/索引越界校验；服务端创建蓝图新增权杖持有、体积/坐标范围校验与发包冷却限流。
- **创造蓝图大炮防护**：创造大炮补齐世界高度、世界边界与已加载区块检查，加入单 tick 扫描上限并复用方块状态缓存。
- **客户端会话与 HTTP 引擎升级**：退出世界时自动取消在途 AI 任务并清理 `PonderSessionState`；AI 客户端升级为共享 JDK `HttpClient`（支持连接复用、系统代理与取消中断），线程池改为有界守护线程池，并支持通过 `SMARTBUILDER_API_KEY` 环境变量回退读取密钥。
- **加载器适配层整理**：抽取薄层 `PlatformBridge` 统一两端菜单、NBT 压缩导出、物品数据与发包调用，精简共享源码构建期替换规则。

### English

Supports **Minecraft 1.20.1 / Forge 47.3.7+ (Java 17)** and **Minecraft 1.21.1 / NeoForge 21.1.268 (Java 21)**. Install only the JAR matching your loader: `smartbuilder-forge-1.20.1-1.3.2.jar` or `smartbuilder-neoforge-1.21.1-1.3.2.jar`.

- **Dual-Loader Releases**: Built from shared sources for both Forge 1.20.1 (minimum lowered to **Forge 47.3.7+**) and NeoForge 1.21.1.
- **Master Architect Visual Review & Retries**: Added orthographic build projection review, reference comparison, batched camera views, in-place rate-limit retries, and compressed Ponder image uploads.
- **Multiplayer & Decompression Hardening**: Enforced 32 MiB decompressed stream cap plus palette/change/index bounds in `BlueprintData`, and server-side wand possession, volume/bounds, title length, and per-player cooldown validation in `CreateBlueprintPayload`.
- **Creative Blueprint Cannon Guardrails**: Added world height, world border, loaded-chunk, and per-tick scan-batch guards with cached target block state parsing.
- **Session Cleanup & HTTP Client Upgrade**: Automatically cancels active AI tasks and clears `PonderSessionState` on world disconnect; upgraded `OpenAiArchitectClient` to shared JDK `HttpClient` with bounded daemon thread pools and `SMARTBUILDER_API_KEY` environment variable fallback.
- **Loader Adapter Cleanup**: Introduced a thin `PlatformBridge` across NeoForge and Forge to replace brittle build-time text substitutions for menus, compressed NBT export, item data, and networking.

## [1.3.0] - 2026-12-12

适用于 **Minecraft 1.21.1 / NeoForge 21.1.268**。升级时请先移除旧版或测试版 JAR，再安装 `smartbuilder-1.3.0.jar`。

### 大师模式：让建筑 Agent 持续设计和修改同一个场景

- **直接施工**：Agent 可在一次回复中提交建模脚本和材质，看到实际方块、改动数量和 Ponder 截图后，自主决定继续施工、局部修改还是完工。
- **关联修改**：一次可联动修改最多 5 个已有图层。例如先旋转巨门，再按新的连接点重建祭道和石桥。脚本全部执行成功后统一提交，中途出错保留原场景。
- **续建与修稿**：共享 JS 函数库和指定材质随项目保存。小型项目续建时自动载入脚本，失败改稿可按行修复，无需从头生成。
- **空间与材料查询**：可查询地形、建筑高度、近似净空和指定位置的方块，按形状和色卡查找并指定实际方块。局部改色保留其他部位的方块状态。
- **视觉反馈**：支持自主选择 Ponder 镜头，两个角度可合并为一张对照图。图片反馈需要支持视觉输入的模型，截图失败不影响已提交的建筑。
- **减少重复查询**：支持批量查询、复用未变化的结果和保留未解决的错误。界面显示具体工具操作，连续查询时提醒 Agent 推进施工，不因此强制终止任务。
- **修复**：调整连接点检查时机，避免旧连接引用在脚本运行前拦截修改；兼容未标注语言的 JS 代码块。

### English

For **Minecraft 1.21.1 / NeoForge 21.1.268**. Replace the previous or development JAR with `smartbuilder-1.3.0.jar`.

- The Master Architect agent can submit scripts and materials together, then use block changes and Ponder views to decide what to do next.
- Revise up to five connected layers together. Later scripts see updated anchors, and a script failure leaves the previous scene intact.
- Shared JS libraries and exact block choices persist across sessions. Small projects preload scripts, and failed drafts can be patched by line.
- Inspect terrain, height, approximate clearance and block columns. Search compatible materials and repaint selected parts without changing other block states.
- Compare two camera angles in one image with a vision-capable model. A failed capture does not discard committed work.
- Batch inspections, reuse unchanged results, retain unresolved errors and show tool-specific progress. Repeated inspections prompt the agent to move forward without forcing a stop.
- Fixed premature rejections caused by old anchor references and added support for JS code fences without a language label.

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
