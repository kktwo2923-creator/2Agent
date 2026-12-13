# 构建 2Agent Android

[返回首页](README.md) · [第三方组件](THIRD_PARTY_NOTICES.md) · [运行时设计](docs/ARCHITECTURE.md)

当前目标：`top.ktwo.twoagent.tricore`，`1.16.4` / `54`，`arm64-v8a`，`minSdk 26`，`targetSdk 35`，`compileSdk 36`。手机上运行应用和在电脑上构建应用是两件事：**构建不需要 Root**。

## 1. 工具链

以下脚本面向 Linux x86-64，建议用独立的构建环境。

| 工具 | 要求 |
| --- | --- |
| JDK、Gradle | JDK 17，仓库内 Gradle Wrapper 8.13 |
| Android | SDK Platform 36、Build Tools 35.0.0、NDK r27c (`27.2.12479018`) |
| 本机工具 | Bash、curl、Node.js ≥ 22.19、Python 3.12、Git |
| ARM64 静态助手 | `aarch64-linux-musl-gcc`，提供 Linux UAPI 头，支持 `-static-pie`、`open_tree`、`mount_setattr`、`move_mount` |
| Go 绑定 | Go ≥ 1.25.5、`gomobile`、`gobind`，使用 `deps/rclone-mobile/go.mod` 的版本 |

确认 `ANDROID_HOME` 指向已安装的 Android SDK，`JAVA_HOME` 指向 JDK 17。安装 Android 组件前请阅读其许可条款。

```bash
sdkmanager 'platforms;android-36' 'build-tools;35.0.0' 'ndk;27.2.12479018' 'platform-tools'
export ANDROID_NDK_HOME="$ANDROID_HOME/ndk/27.2.12479018"
export PATH="$(go env GOPATH)/bin:$PATH"
mobile=v0.0.0-20260813181013-1960c775504c
go install golang.org/x/mobile/cmd/gomobile@"$mobile"
go install golang.org/x/mobile/cmd/gobind@"$mobile"
gomobile init
```

## 2. 生成 APK

从仓库根目录运行：

```bash
node tools/bridge.test.mjs
bash tools/build-android.sh
```

输出路径：`src/android/app/build/outputs/apk/github/release/app-github-release.apk`。

脚本按顺序恢复并校验用户态库、打包 MCP 源码、编译 ARM64 助手与 JNI 库、构建 rclone AAR，最后执行 `:app:assembleGithubRelease`。这些步骤不能只靠打开 Android Studio 自动完成。生成的 `.so`、`.aar`、解释器数据和 APK 不作为日常源码提交。

## 3. 依赖恢复与离线使用

`node tools/prepare.cjs` 只准备下载依赖及 MCP ZIP，不编译 Go、C 或 Kotlin。它从 Alpine 3.21 的官方镜像或指定镜像站读取固定版本的归档，并从 JitPack 获取 VAD。只拷贝 [锁定清单](tools/dependencies.json) 指定的文件，验证下载及提取内容的 SHA-256。不运行安装脚本，不在手机上安装系统镜像。

- 默认下载缓存：`.cache/2agent/`。可设置 `TWOAGENT_CACHE` 指向另一目录。
- 完整缓存已有时可用 `node tools/prepare.cjs --offline`。这仅保证该步骤离线；Go、Android SDK 和 Gradle 仍需提前备好依赖。
- 如果镜像清理了旧文件，可从可信归档按清单里的文件名和校验值补齐缓存。不要为解决下载失败而跳过哈希校验。
- Pi 入口已随源码提供。如需重新打包，请看 [Pi 构建说明](tools/pi/README.md)。修改任一核心文件后，应同步更新 `assets/agent-runtime/runtime.txt` 与 `tools/dependencies.json` 中相应的 SHA-256。后者是构建期校验，前者是应用运行时校验。

## 4. 签名、差异与验收

本仓库不包含发布私钥或私有 OAuth 参数。默认使用 Gradle 构建机的开发签名，自编译包一般不能覆盖其他证书签出的安装包。不要为换签清除现有应用数据，先做好可验证的备份。需要自己签名时，参考 [`app/build.gradle.kts`](src/android/app/build.gradle.kts) 的 `MINIS_KEYSTORE_*` 选项，凭据只放本地安全环境。

`docs/BUILD54.sha256` 是原始构建输入记录（不含更新过的 Wrapper）。54 版当时使用 Windows、Gradle 8.13 和本地重封装的 rclone AAR；公开构建入口改为从 Go 源码生成该 AAR，并重新编译本地助手。构建时间、平台、签名、工具链和原生文件的差异会影响产物哈希。**不承诺位级可复现**，此公开 Linux 脚本未完成全链路构建验收。可核对的结果见 [验证记录](docs/VERIFICATION.md)。
