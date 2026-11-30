<div align="center">

<img src="src/main/resources/smartbuilder.png" alt="SmartBuilder Logo" width="128" height="128" />

# SmartBuilder（智能建筑）

**面向 Minecraft 的 AI 建筑规划、类思索 3D 交互预览与蓝图大炮自动建造模组**

[English](README.md) | **简体中文**

[![Minecraft](https://img.shields.io/badge/Minecraft-1.21.1-62B47A?style=flat-square)](https://www.minecraft.net/)
[![Loader](https://img.shields.io/badge/Loader-NeoForge-E27D3A?style=flat-square)](https://neoforged.net/)
[![Dependencies](https://img.shields.io/badge/前置依赖-完全独立-3B82F6?style=flat-square)]()
[![License](https://img.shields.io/badge/开源协议-MIT-94A3B8?style=flat-square)](LICENSE)

</div>

---

## 模组简介

**SmartBuilder** 是一款面向 Minecraft 1.21.1（NeoForge）的**完全独立** AI 建筑规划与自动建造模组。无需任何前置模组，即可在游戏内框选场地、在类机械动力“思索（Ponder）”的 3D 交互窗口中与任意 OpenAI 兼容大模型多轮打磨建筑设计、自动适配当前整合包中的真实方块材质，并一键交由内置的**蓝图大炮**自动建造，或导出为 **Litematica / Forgematica 投影文件（`.litematic`）**。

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
  - 预览界面支持零成本随时切换色卡源：**全模组 / 仅原版 / 仅背包**。

### 3. 思索式 3D 交互预览与后台生成
- **3D 交互微缩舞台**：左键拖拽旋转、右键拖拽平移、滚轮缩放、高度层切片（`Y-` / `Y+` / `全层`）、外圈环境开关、仅看差异开关、白模/涂装视图切换，并叠加红/黄/蓝三色方位坐标轴（`+X 东`、`+Y 上`、`+Z 南`）。
- **多模态 3D 视口截图**：点击 **「截取演示图」** 一键裁剪当前角度的 3D 预览画面，随对话发送给支持视觉的多模态模型（GPT-4o、Gemini、Qwen-VL 等）。
- **关闭界面后台运行**：提交需求后可直接按 `ESC` 关闭窗口继续游玩！SSE 流式思考与生成字数在快捷栏上方 ActionBar 实时显示，关键进度节点播报至游戏聊天栏，完成后播放提示音。
- **会话持久化、撤销与轻量续改**：关闭重开不丢失 3D 预览和可滚轮翻看的聊天记录；支持 20 步 **「撤销」**；每栋建筑固定 `conversationId`，后续细节修改不再重复发送庞大分类表与地形数据，省 Token 且更快。
- **内置离线演示**：点击 **「演示」** 无需配置 API Key 即可立即体验 3D 预览 → 导出投影 / 蓝图大炮建造的完整流程。

### 4. 独立蓝图大炮 & `.litematic` 投影导出
- **差异蓝图与蓝图大炮**：仅记录内圈中与真实世界不同的方块（自下而上排序）生成**智能建筑蓝图**。放入**蓝图大炮**后，支持从内置 3×3 供料槽及**紧贴大炮的箱子/木桶**自动抽取材料（创造模式可开「免费: 开」），附带抛物线粒子轨迹与 **1 tick / 方块（每秒 20 格）高速模式**。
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

## AI 接口配置

可在游戏菜单 **「模组 → SmartBuilder → 配置」** 或 3D 预览窗右上角 **「API 配置」** 中直接填写，支持任意 OpenAI 兼容接口：

| 服务商 | API 接口地址 | 推荐模型示例 |
| :--- | :--- | :--- |
| **DeepSeek** | `https://api.deepseek.com/v1/chat/completions` | `deepseek-chat` / `deepseek-reasoner` |
| **OpenAI** | `https://api.openai.com/v1/chat/completions` | `gpt-4o-mini` / `gpt-4o` |
| **本地 Ollama** | `http://localhost:11434/v1/chat/completions` | `qwen2.5-coder:14b`（API Key 可留空） |
| **Gemini（OpenAI 兼容）** | `https://generativelanguage.googleapis.com/v1beta/openai/chat/completions` | `gemini-2.0-flash` |

- 配置文件路径：`<游戏运行目录>/config/smartbuilder-client.toml` 与 `smartbuilder-common.toml`
- 调试日志路径：`<游戏运行目录>/logs/smartbuilder-debug.log`
- 导出投影路径：`<游戏运行目录>/schematics/*.litematic`

---

## 合成配方

- **智能建筑权杖**：`木棍` + `金锭` + `钻石`（斜向排列）
- **蓝图大炮**：`铁锭` + `发射器` + `金锭` + `铁块`

---

## 从源码构建

需要 **JDK 21**。

```bash
git clone https://github.com/<你的用户名>/SmartBuilder.git
cd SmartBuilder
./gradlew build
```

编译产物位于 `build/libs/smartbuilder-<版本号>.jar`。

## 开源协议

本项目基于 [MIT License](LICENSE) 开源。
