# LiteChunk

Android 上的 Minecraft 存档互转工具：把 Java 版存档和基岩版存档互相转换，只做这一件事——选存档 → 选目标版本 → 转换 → 保存 / 分享 / 导入游戏。

- 包名 `com.frenetic.litechunk`，最低系统 Android 8.1（API 27）
- MIT 许可；非官方项目，与 Mojang Studios、Microsoft 无关

## 它能做什么

- **Java 版 ⇄ 基岩版双向转换**，覆盖引擎支持的全部版本（目标版本列表可搜索）
- **实体转换**（可选，默认开启）：生物、装备、骑乘与拴绳、村民职业与交易、掉落物与经验球等，两个方向都会跟随存档
- **压缩包直接导入**：zip / `.mcworld` / RAR 4·5 / 7z / tar / tar.gz（纯 Java 解压，无需先解压）
- **存档详情页**：只读诊断 + 白名单修补 `level.dat`（改名、游戏模式、难度、种子、出生点、版本号等）
- **导入到游戏**：Java 版启动器（FCL / Zalith Launcher 2 / PojavLauncher，Shizuku 直写）、基岩版与中国版 Minecraft
- **中国版基岩存档**：识别、解密 / 加密（普通 `0x80` XOR）与 Shizuku 导入
- 从其它应用分享 /「打开方式」导入；输出命名模板；界面简体中文 / English / 日本語

## 下载安装

到 [Releases](https://github.com/FreneticWind60/LiteChunk/releases) 下载最新的 APK 直接安装，覆盖安装保留数据。
各版本的新特性与已知局限见 [docs/version.md](docs/version.md)。

<!-- TODO: 此处可放置应用截图（转换页 / 文件页 / 存档详情页各一张） -->

## 遇到问题

- 先看 [docs/version.md](docs/version.md) 对应版本的「已知局限」和 [docs/faq.md](docs/faq.md)
- 仍然解决不了的，到 [Issues](https://github.com/FreneticWind60/LiteChunk/issues) 反馈，附上应用内日志

## 给开发者

转换引擎来自 [Chunker](https://github.com/HiveGamesOSS/Chunker) 的裁剪版，由
[ChunkBridge SDK](https://github.com/FreneticWind60/ChunkBridge) 以 AAR 形式提供（引擎 dex 内嵌，跑在独立的
`:chunkbridge` 进程）；本仓库只保留界面、队列调度与文件流。

### 构建环境

- JDK 17+（推荐 Android Studio 自带 JBR）
- Android SDK Platform 37、Build-Tools 37.0.0
- SDK 以 git submodule 接入，克隆时请带 `--recursive`（详见 [docs/build.md](docs/build.md)）：

```bash
git clone --recursive https://github.com/FreneticWind60/LiteChunk.git
# 已克隆的仓库补齐 submodule：
git submodule update --init --recursive
```

```bash
./gradlew :app:assembleDebug   # 产物在 app/build/outputs/apk/
```

release 构建在配置好 `keystore.properties` 与 keystore（`.jks`）文件后自动签名；未配置时产出 unsigned 包。签名配置与发布流程详见 [docs/build.md](docs/build.md)。

### 工程结构

- `app/` 应用模块：界面、队列调度、文件流、导入导出（`ui/` `transfer/` `io/` `util/` 四个子包）
- `chunkbridge/` ChunkBridge SDK（git submodule，Gradle 复合构建接入）
- `website/` 官网静态站（发布到 GitHub Pages，不参与 App 构建）

逐目录、逐类的职责说明见 [docs/map.md](docs/map.md)。

### 文档索引

- [docs/version.md](docs/version.md) — 版本迭代记录（与 GitHub Releases 同步维护）
- [docs/map.md](docs/map.md) — 仓库目录与代码结构地图
- [docs/build.md](docs/build.md) — 构建与签名详细指南
- [docs/faq.md](docs/faq.md) — 常见问题
- [THIRD-PARTY.md](THIRD-PARTY.md) — 第三方组件与许可
- [LICENSE](LICENSE) — MIT 许可

## 致谢

- **[HiveGamesOSS/Chunker](https://github.com/HiveGamesOSS/Chunker)** — 项目的基础核心，诸多设计思路与实现受益于它。
- **[RealBurst/arcana](https://github.com/RealBurst/arcana)** — 压缩/解压环节的可靠支持。
- **[Dozener](https://github.com/DozenesStudio)** — 同类项目 Chunkoid 上的奠基性工作，为立项与推进提供了关键信心。
- **[Dicecan](https://github.com/Dicecan)** — 实体转换方面的巨大帮助与技术支持。

感谢所有关注、使用和反馈 LiteChunk 的朋友。开源的意义在于互相成就、相互学习，LiteChunk 也将以开放的态度回馈社区。
