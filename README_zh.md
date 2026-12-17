<div align="center">

<img src="src/main/resources/smartbuilder.png" alt="SmartBuilder Logo" width="128" height="128" />

# SmartBuilder（智能建筑）

**面向 Minecraft 的 AI 建筑规划、类思索 3D 交互预览与蓝图大炮自动建造模组**

[English](README.md) | **简体中文**

[![Minecraft](https://img.shields.io/badge/Minecraft-1.20.1%20%7C%201.21.1-62B47A?style=flat-square)](https://www.minecraft.net/)
[![Loader](https://img.shields.io/badge/Loader-Forge%20%7C%20NeoForge-E27D3A?style=flat-square)](https://neoforged.net/)
[![Dependencies](https://img.shields.io/badge/前置依赖-完全独立-3B82F6?style=flat-square)]()
[![License](https://img.shields.io/badge/开源协议-MIT-94A3B8?style=flat-square)](LICENSE)

</div>

---

## 下载与安装

SmartBuilder **v1.3.2** 支持 **Minecraft 1.20.1 / Forge 47.3.7+（Java 17）** 和 **Minecraft 1.21.1 / NeoForge 21.1.268（Java 21）**。只安装与游戏和加载器匹配的一个 JAR，无需额外前置模组。

1. 下载与你加载器对应的 JAR：
   - NeoForge 1.21.1：[smartbuilder-neoforge-1.21.1-1.3.2.jar](https://github.com/xuebogod-lab/smartbuilder/releases/download/v1.3.2/smartbuilder-neoforge-1.21.1-1.3.2.jar)
   - Forge 1.20.1：[smartbuilder-forge-1.20.1-1.3.2.jar](https://github.com/xuebogod-lab/smartbuilder/releases/download/v1.3.2/smartbuilder-forge-1.20.1-1.3.2.jar)
2. 将 JAR 放入 Minecraft 实例的 `mods` 文件夹。升级时先移除旧版 SmartBuilder JAR。
3. 启动游戏并[配置 AI 接口](#ai-接口配置)。多人联机时，客户端和服务端都需要更新到 v1.3.2。

[查看正式版更新说明](https://github.com/xuebogod-lab/smartbuilder/releases/tag/v1.3.2)

---

## 模组简介

**SmartBuilder** 是一款面向 Minecraft（Forge 和 NeoForge）的**完全独立** AI 建筑规划与自动建造模组。无需任何前置模组，即可在游戏内框选场地、在类机械动力“思索（Ponder）”的 3D 交互窗口中与任意 OpenAI 兼容大模型多轮打磨建筑设计、自动适配当前整合包中的真实方块材质，并一键交由内置的**蓝图大炮**自动建造，或导出为 **Litematica / Forgematica 投影文件（`.litematic`）**。

---

## 核心特性

### 1. 双圈环境 & 单独建筑双模式权杖
- **双圈环境模式**（默认）：框选**外圈（参考范围）**与**内圈（施工范围）**。外圈自动过滤树叶、树干与草丛等植被，精准提取真实地表坡度、水面与周边材质风格，让悬崖、山坡与水岸建筑自然扎根不悬空。
- **单独建筑模式**：按 **`Shift + 左键`** 一键切换，仅框选内圈、不发送外部环境信息，适合在平地自由发挥创意。
- 世界内实时渲染 3D 高亮线框（**青色** = 外圈参考范围，**绿色** = 内圈施工范围）。

### 2. 两阶段「自由脚本白模 + 全整合包色卡」AI 管线
- **阶段一：17 种通用几何白模（VoxelScript 沙箱引擎）**
  - 告别死板的 JSON 积木模板与上万行原始坐标：AI 编写紧凑的 JS 风格建房微脚本（支持循环、数组、`for-of`、自定义函数、`sin`/`cos`/`noise` 曲线，以及实时地形查询 `groundY(x, z)`、`isWater(x, z)`、`pillarDown(...)`）。
  - 完整支持 Minecraft **17 种通用建筑方块几何类型**：整块、三轴柱体、正放/倒置楼梯、上下半砖、石墙/矮墙、栅栏、竖直/水平活板门、双格门、整块玻璃、玻璃板、站立/悬吊灯笼、火把、花盆、树叶、铁链、地毯，以及 24 种 `decor` 室内外家具装饰（篝火、木桶、切石机、堆肥桶、熔炉、书架等）。
- **阶段二：RGB 色彩质感涂装（天然兼容任意整合包）**
  - AI 无需背诵任何 Mod 方块 ID，只需为每个建筑部位指定 `#RRGGBB` 色彩与质感（`stone` / `wood` / `plaster` / `metal` / `glass` / `leaves` / `wool`）。
  - 本地 **ModpackBlockMatcher** 自动扫描原版 + **当前整合包中所有已安装 Mod 的建筑方块**（自动屏蔽机器、容器与非完整方块），按「几何形态 + 质感 + 视觉 RGB 距离」匹配最接近的真实方块。
  - 普通权杖的预览界面可在**生存**、**全原版**和**整合包**色卡之间切换，无需额外调用模型。

### 3. 思索式 3D 交互预览与后台生成
- **3D 交互微缩舞台**：左键拖拽旋转、右键拖拽平移、滚轮缩放、高度层切片（`Y-` / `Y+` / `全层`）、外圈环境开关、仅看差异开关、白模/涂装视图切换，并叠加红/黄/蓝三色方位坐标轴（`+X 东`、`+Y 上`、`+Z 南`）。
- **多模态 3D 视口截图**：点击 **「截取演示图」** 一键裁剪当前角度的 3D 预览画面，随对话发送给支持视觉的多模态模型（GPT-4o、Gemini、Qwen-VL 等）。
- **关闭界面后台运行**：提交需求后可直接按 `ESC` 关闭窗口继续游玩！SSE 流式思考与生成字数在快捷栏上方 ActionBar 实时显示，关键进度节点播报至游戏聊天栏，完成后播放提示音。
- **会话持久化、撤销与轻量续改**：关闭重开不丢失 3D 预览和可滚轮翻看的聊天记录；支持 20 步 **「撤销」**；每栋建筑固定 `conversationId`，后续细节修改不再重复发送庞大分类表与地形数据，省 Token 且更快。

### 4. 独立蓝图大炮 & `.litematic` 投影导出
- **差异蓝图与蓝图大炮**：仅记录内圈中与真实世界不同的方块（自下而上排序）生成**智能建筑蓝图**。放入**普通蓝图大炮**后，即可滚动查看缺料清单。大炮会读取**相邻的箱子或木桶**，库存变化会自动反映到清单上。缺料时会保存进度并暂停，补货后可手动继续。「撤销打印」可以恢复最近一次打印直接改动的方块，跳过后来状态发生变化的位置。创造蓝图大炮仍可免材料打印。
- **一键导出投影文件**：点击 **「导出投影」**，直接生成标准 `.litematic` 文件并保存至 `<游戏运行目录>/schematics/`，可在 Litematica / Forgematica 投影列表中直接加载使用。

---

## 操作指南

| 按键操作 | 功能说明 |
| :--- | :--- |
| **`Shift + 左键`**（方块或空气） | 切换 **双圈环境模式** ↔ **单独建筑模式** |
| **`Shift + 右键`**（方块或空气） | 在双圈模式下切换 **外圈** ↔ **内圈** 选点 |
| **`左键方块`** | 设定角点 1（不会破坏方块） |
| **`右键方块`** | 设定角点 2 |
| **`右键空气`** | 打开 3D 思索预览与 AI 建筑师对话窗口 |

---

## 大师建筑 Agent

1. 手持**大师建筑杖**，按 **`Shift + 右键`** 点击方块设定场地中心，或对空气操作以脚下位置为中心。
2. 右键打开六向范围设置，填写各方向的扩展距离，再点击**「确定范围并开始 3D 渲染」**。
3. 在预览页用一条指令描述整个项目。Agent 读取地形、制定总图，再根据已有成果在同一选区内逐步施工。道路、台阶和入口可以使用前序步骤的实测连接点衔接。
4. 在 Ponder 中查看并确认蓝图。要继续修改，在同一世界、同一维度重新打开原选区，描述想改的内容。Agent 可以读取已保存的脚本、配色、实际方块、连接点和截图，并按施工步骤局部修改。

Agent 通过 Rhino 运行程序化脚本生成白模，再按部位从自然方块、生存中已获取的方块、全部原版方块或整合包方块中匹配实际材料。滚轮以光标为中心缩放。使用视觉模型时，保持 3D 预览窗口开启，让 Agent 拍摄 **1920 × 1200** 的 Ponder 评审图。评审或返工未能完成时，会保留最后一版可用建筑并记录遗留问题。AI 接口连接失败时最多自动重连十次。

可继续编辑的项目保存在 `<游戏运行目录>/smartbuilder/projects/`。每次任务的脚本、截图和 API 调用记录保存在 `<游戏运行目录>/smartbuilder/work/<任务 ID>/`，其中 `api-calls.json` 汇总调用耗时和 Token 用量。 可查看 `accepted-scene.json` 核对最终蓝图，按编号对照 `call-*.json` 和 `turn-*-result.txt` 复盘模型请求与工具结果。

---

## AI 接口配置

可在 **「模组 → SmartBuilder → 配置 → AI 客户端配置 → 模型设置」** 或 3D 预览窗的 **「API 配置」** 中填写 OpenAI 兼容接口。支持获取服务商提供的模型列表，并根据接口返回的选项选择思考强度。

- 配置文件路径：`<游戏运行目录>/config/smartbuilder-client.toml` 与 `smartbuilder-common.toml`
- 调试日志路径：`<游戏运行目录>/logs/smartbuilder-debug.log`
- Agent 的可编辑项目保存在 `<游戏运行目录>/smartbuilder/projects/`，每次任务的工作文件保存在 `<游戏运行目录>/smartbuilder/work/<任务 ID>/`。
- 导出投影路径：`<游戏运行目录>/schematics/*.litematic`

---

## 合成配方

- **智能建筑权杖**：`木棍` + `金锭` + `钻石`（斜向排列）
- **蓝图大炮**：`铁锭` + `发射器` + `金锭` + `铁块`

---

## 从源码构建

```bash
git clone https://github.com/xuebogod-lab/smartbuilder.git
cd smartbuilder
./gradlew dualBuild
```

使用 JDK 21 运行 Gradle，并提供 JDK 17 工具链。两个安装包统一输出到 `build/dual/`。`forge1201/build/devlibs/` 下的是开发包，不能安装到游戏中。

## 开源协议

本项目基于 [MIT License](LICENSE) 开源。
