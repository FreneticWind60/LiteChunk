# LiteChunk 代码地图

本文面向开发者，按目录说明仓库内各文件/文件夹的职责。版本历史见 [version.md](version.md)。

当前版本基线：1.22.1 build5 pr5（ChunkBridge SDK 1.0.5 / Chunker 1.22.1）。

## 顶层

| 路径 | git | 职责 |
| --- | --- | --- |
| `app/` | 是 | 应用模块：界面、队列调度、文件流、导入导出（详见下文） |
| `chunkbridge/` | submodule | ChunkBridge SDK（`FreneticWind60/ChunkBridge`），以 Gradle 复合构建（`includeBuild`）接入；转换、检测、`level.dat` 读写全部经它的 `ChunkBridge` 门面完成。SDK 自身的说明见其仓库 README 与 `docs/INTEGRATION.md` |
| `website/` | 是 | 官网静态站：`index.html`（首页）、`doc.html`（使用文档）、`sdk.html`（SDK 介绍）、`log.html`（更新日志）、`about.html`，共用 `common.css` / `common.js` / `favicon.svg`；发布到 GitHub Pages，不参与 App 构建 |
| `keystore/` | 否（gitignored） | 正式发布签名 keystore；配套的 `keystore.properties`（仓库根，同样 gitignored）。存在时 `assembleRelease` 自动签名，否则产出 unsigned 包。|
| `gradle/` + `gradlew` / `gradlew.bat` | 是 | Gradle wrapper |
| `settings.gradle.kts` | 是 | 只 include `:app`；把 `chunkbridge/` 注册为 included build 并做依赖替换，路径可用 `-Pchunkbridge.sdk.dir=` 覆盖 |
| `build.gradle.kts` | 是 | 只声明 AGP 插件版本 |
| `gradle.properties` | 是 | JVM 参数、AndroidX 开关等 |
| `.gitignore` / `.gitmodules` | 是 | 忽略构建产物/签名/local.properties；submodule 声明 |
| `README.md` | 是 | 项目简介与构建方法 |
| `docs/` | 是 | `version.md`（版本迭代记录）、`map.md`（本文件）、`build.md`（构建与签名指南）、`faq.md`（常见问题） |
| `THIRD-PARTY.md` | 是 | 第三方组件（Chunker、Fluent System Icons、Maven 依赖）许可清单 |
| `LICENSE` / `LICENSE-APACHE-2.0` | 是 | MIT 主许可；Apache-2.0（第三方组件用） |

## `app/` 模块

- `app/build.gradle.kts`：compileSdk 37 / targetSdk 37 / minSdk 27（Android 8.1），依赖 `com.frenetic.chunkbridge:chunkbridge:1.0.5`（复合构建下版本号被忽略）；`versionCode = major*10^8 + minor*10^6 + patch*10^4 + build*100 + stage`（stage 1..49 为预览 pr/pt，50 为正式）。
- `app/src/main/AndroidManifest.xml`：权限（通知、前台服务、网络、唤醒锁、电池优化白名单引导）、`largeHeap`、`ImportActivity` 别名（分享 / 打开方式入口）；转换前台服务由 SDK 的 manifest 合并进来。
- `app/src/main/res/`：布局与文案，`values`（中文）/ `values-en` / `values-ja` / `values-night` 四套；新增文案要三语同步。

### 代码根：`app/src/main/java/com/frenetic/litechunk/`

四个子包 + 根包：

**根包**

| 类 | 职责 |
| --- | --- |
| `LiteChunkApp` | Application：先关 LevelDB mmap（API<33 会 `NoSuchMethodError`）、`ChunkBridge.initialize(this)`、主题与语言应用 |

**`ui/` — 界面层（Activity / Fragment / Adapter / 自绘控件）**

| 类 | 职责 |
| --- | --- |
| `MainActivity` | 主页：转换卡片 + 队列页容器，转换期间加 `FLAG_KEEP_SCREEN_ON` |
| `ConvertFragment` | 转换页：源选择、目标格式/版本选择、发起转换与进度展示 |
| `FilesFragment` | 文件管理页：inbox/output 文件列表、导入存档入口 |
| `LevelActivity` | `level.dat` 详情编辑：白名单字段的读取/修改，临时文件写回压缩包 |
| `AboutActivity` | 关于页 + 应用内更新检查（GitHub Releases） |
| `ChineseMigrationUi` | 网易（中国版）存档迁移的专用界面流程 |
| `ProgressSheets` | 转换进度底部弹层（全局唯一） |
| `BusyState` | 「页面正在忙」统一状态，防重复提交 |
| `OutputActions` / `ChineseActions` | 行内操作动作表（导出/分享/移交启动器等） |
| `OutputAdapter` / `QueueAdapter` / `FileAdapter` / `VersionAdapter` | 输出文件、转换队列、文件、版本选择各列表的 RecyclerView 适配器 |
| `SwipeRevealLayout` | 手写滑动露出操作按钮的容器 |
| `LevelText`（ui 辅助） | NBT 字段键 → 界面文案映射与回退 |

**`transfer/` — 转换调度层**

| 类 | 职责 |
| --- | --- |
| `Controller` | 对 SDK 的调用门面：`inspectLevel` / `applyLevel` / 转换任务下发与队列推进 |
| `Store` | 队列与输出清单的内存仓库 + 持久化，跨页面共享 |
| `Job` | 一次转换任务的描述与结果解析；`describe()` 把错误映射为本地化文案 |
| `QueueItem` | 队列条目数据类 |
| `MemoryPlan` | 按存档大小选择线程数/缓冲的内存计划 |
| `BusyState`（见上） | 归属 transfer/ui 共用的忙状态封装 |

**`io/` — 文件与压缩包层**

| 类 | 职责 |
| --- | --- |
| `Paths` | 应用内目录布局：inbox/、output/、cache 临时区 |
| `WorldFiles` | 存档识别（嗅探容器类型）、大小格式化、目录/zip 工具 |
| `Archives` | 7z/rar/tar 等容器整包解压与预估大小（经 Arcana） |
| `LevelDatZip` | zip 容器内 `level.dat` 的单条目抽取与原地重写（兄弟临时文件 + 替换） |
| `Inbox` | 分享进来文件的预检（格式拒绝原因 → 本地化文案，避免白拷大文件） |
| `Importers` | 各来源（SAF/分享/MediaStore）导入流程 |
| `JavaImport` / `ChineseImport` | Java 版与网易（中国）版专用导入：FCL 直写、ZL2/Pojav 路线、shell 协议迁移 |
| `Launchers` | 已装启动器探测（FCL 优先：唯一可直接写入） |
| `ShizukuShell` | 经 Shizuku 以 shell 用户执行命令（失败回退 zip 导出） |
| `OutputProvider` | `output/` 的只读 ContentProvider（防路径穿越） |

**`util/` — 通用工具**

| 类 | 职责 |
| --- | --- |
| `Localization` | 无 Context 代码的字符串查找；按语言偏好自建 Resources（服务进程 AppCompat 不生效） |
| `Limits` | 解压/导出的大小上限（绝对上限 + 压缩比分数） |
| `Space` | 剩余空间估算（×2 系数，仅提醒不拦截） |
| `Naming` | 输出命名模板与扩展名选择 |
| `Updates` | GitHub Releases 更新检查 + 版本表解析 |
| `LevelText` / `LevelNameReader` | NBT 字段文案映射、存档名读取（跳过式 NBT 解析） |
| `Formats` | 格式目录/常量 |

## 如何快速定位功能代码

按一条转换的执行顺序找，最快：

1. **界面入口**：转换流程从 `ui/ConvertFragment` 开始（选源存档、目标格式与版本、点开始）；文件页入口是 `ui/FilesFragment`。
2. **调度**：`ConvertFragment` 通过 `transfer/Controller` 与 SDK 交互——`inspectLevel` 识别存档、下发转换任务并推进队列；队列状态在 `transfer/Store`，单次任务的描述与错误文案映射在 `transfer/Job`。
3. **引擎**：`Controller` 之下全部是 ChunkBridge SDK（`chunkbridge/` submodule），转换内核不在本仓库；SDK 的边界说明见其仓库 README 与 `docs/INTEGRATION.md`。
4. **文件与导入导出**：`io/Paths` 定义 inbox/output 目录；导入来源分流在 `io/Importers`，压缩包解压在 `io/Archives`，`level.dat` 原地改写在 `io/LevelDatZip`；「导入到启动器/游戏」在 `io/JavaImport`（FCL / ZL2 / Pojav 路线）与 `io/ChineseImport`（中国版），Shizuku 通道在 `io/ShizukuShell`，启动器探测在 `io/Launchers`。
5. **改一个界面文案**：在 `app/src/main/res/values(-en/-ja)` 三套里同步加字符串；NBT 字段的中文名映射在 `util/LevelText`。
6. **更新检查**：`util/Updates`（GitHub Releases 版本表解析）。

## 构建速查

```bash
./gradlew :app:assembleDebug      # 默认用 chunkbridge/ submodule
./gradlew :app:assembleDebug -Pchunkbridge.sdk.dir=<另一份 SDK 检出路径>
./gradlew :app:assembleRelease    # 有 keystore.properties 时自动签名
```

环境要求、签名配置与发布流程详见 [build.md](build.md)。产物在 `app/build/outputs/apk/`。App 侧无自动化测试，回归靠编译 + 真机手测；引擎与 SDK 测试在 SDK 仓库里。
