# SmartBuilder 双版本维护约定

同一功能默认同步支持 Minecraft 1.20.1 Forge 47.3.7+（Java 17）和 1.21.1 NeoForge 21.1.268（Java 21）。版本号只改根目录 gradle.properties 的 mod_version。

- 建筑 Agent、脚本、预览逻辑、蓝图、材料扫描、撤销和资源只维护一份，放在 src/main/java 和 src/main/resources。共用代码采用 Java 17 语法和标准库。公共代码直接参与 NeoForge 编译。
- 加载器入口在 neoforge1211/src/main/java 和 forge1201/src/main/java。新增物品、网络消息、事件或配置入口时，同步注册两端。Forge 网络、NBT 和分片逻辑只写在 Forge 目录。
- forge1201/shared.gradle 的 prepareSharedJava 将公共源码转换为 Forge 视图。不要改 build/generated。简单 API 差异使用精确的替换；局部差异可按独立行 // @neo、NeoForge 代码、// @forge、以 //| 开头的 Forge 代码、// @end 的顺序标记，不嵌套。复杂功能采用同接口的独立适配类，避免复制业务代码。
- 新增资源时核对旧版方块名、标签、配方、掉落表。目录与字段转换位于 forge1201/build.gradle。两端依赖和语言文件需要一致。
- 交付前运行 gradlew.bat dualBuild（Linux 用 ./gradlew dualBuild）。根测试在 NeoForge 上运行；Forge 专项测试使用 JDK 17。双端检查覆盖加载器描述、Java 版本、Rhino、技能、配方、色卡和 AI 类名。只交付 build/dual 的两个包，Forge 必须经过 reobfJar。
- 游戏回归分别用 :forge1201:runClient 和 :runClient。检查配置页、选区、大师生成与截图、修改与撤销、蓝图大炮材料扫描和打印、投影导出。明确区分自动测试、客户端启动和实际游戏内验证。

## 本地版本管理

- 每次完成一轮 Mod 改动，Forge 与 NeoForge 同步使用同一版本号，只修改根目录 gradle.properties 的 mod_version。一轮内的构建重试不重复升版。
- 以 1.3.3 为基线，日常改动只递增第四段：1.3.3 → 1.3.3.1 → 1.3.3.2。没有第四段时按 0 处理。未经用户明确要求，前三段保持不变。
- 用户指定版本号时以指定值为准。用户要求升小版本时第三段加一（如 1.3.3.2 → 1.3.4），要求升大版本时第二段加一并将第三段归零（如 1.3.4.2 → 1.4.0）；两种情况均去掉第四段，下次日常改动再从 .1 开始。第一段仅按用户指定更改。
- 双端构建通过后，在本地 Git 提交本轮相关文件，并添加对应的 v<版本号> 标签。已有标签不得移动或覆盖。仅在用户明确要求时推送 GitHub 或发布发行版。
