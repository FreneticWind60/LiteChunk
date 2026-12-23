# 构建与签名指南

本文面向想自己编译 LiteChunk 的开发者。环境要求与快速上手另见 [README](../README.md)。

## 环境要求

- JDK 17+（推荐 Android Studio 自带的 JBR）
- Android SDK Platform 37 与 Build-Tools 37.0.0
- Git（SDK 以 submodule 形式接入）

## 拿到代码

SDK（`chunkbridge/`）是 git submodule，并以 Gradle 复合构建（`includeBuild`）接入——改 SDK 源码不需要先发布 AAR：

```bash
git clone --recursive https://github.com/FreneticWind60/LiteChunk.git
# 已有仓库补齐 submodule：
git submodule update --init --recursive
```

如果本地另有一份 ChunkBridge SDK 检出，可以用 `-Pchunkbridge.sdk.dir=<路径>` 让构建指向它，而不使用 submodule 目录。

## 编译

```bash
./gradlew :app:assembleDebug      # Debug 包
./gradlew :app:assembleRelease    # Release 包（未配置签名时为 unsigned）
```

产物在 `app/build/outputs/apk/`。

## 签名

release 构建会自动读取仓库根的 `keystore.properties`（与 keystore 文件，两者均已在 `.gitignore` 里），格式：

```properties
storeFile=keystore/release.jks
storePassword=…
keyAlias=…
keyPassword=…
```

- 配置好这两个文件后，`assembleRelease` 产出已签名的 APK；没有配置时产出 unsigned 包。
- **keystore 必须离线备份**：丢失后任何新版本都无法在已安装旧版的设备上覆盖安装（签名不一致）。
- debug 包与正式包签名不同，两者混装需先卸载。

## 版本号规则

`versionCode = major*10^8 + minor*10^6 + patch*10^4 + build*100 + stage`，其中 stage 1..49 为预览版（pr/pt），50 为正式版。

Release tag 用连字符写法（`1.21.0-build1` 或 `v1.21.0-build1`），更新说明写在 GitHub Release 表单里、不进仓库；仓库内的版本记录见 [docs/version.md](version.md)。

## 测试与回归

App 侧目前没有自动化测试，改动后靠编译 + 真机手测回归；转换引擎与 SDK 的测试在 [ChunkBridge SDK 仓库](https://github.com/FreneticWind60/ChunkBridge)里。
