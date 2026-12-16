# 第三方组件与许可 · Third-party notices

2Agent 的应用及本项目修改按 [GNU GPL v3.0](LICENSE)（`GPL-3.0-only`）发布。下列组件仍受各自的许可条款约束；本声明不更改第三方代码、模型或商标的授权。分发二进制时，请针对实际使用的版本提供相应源代码、版权与许可文本，并遵循相应的再分发要求。

## 应用基线

- [OpenMinis/OpenMinis 1.16](https://github.com/OpenMinis/OpenMinis/tree/91901db77349579890c2449d607a19e93caf5274) · GPL-3.0。应用基于其 Android 与 shared 源码，修改范围包括三种核心的调度、Android Chroot、文件保护、原生命令、品牌与构建。原版权、作者及文件许可声明保留。详见 [原始上游清单](docs/OPENMINIS_LICENSES.md)。该清单包含上游 iOS、PRoot 和 Linux 镜像等历史内容，不代表当前产品仍包含这些组件。
- 旧 Pi-Agent 由 [Zhou-Shilin/Aether](https://github.com/Zhou-Shilin/Aether) 衍生。其 [历史声明](https://github.com/kktwo2923-creator/2Agent/blob/legacy/pi-agent/THIRD_PARTY_NOTICES.md) 与贡献记录保留在历史分支。

## 核心和运行时

| 组件 | 来源和许可 |
| --- | --- |
| FreeHand 0.1.5 runtime（上游 main `5f69ac95`） | [Microsoft FreeHand](https://github.com/microsoft/FreeHand/tree/5f69ac95d79d240df9461400c0311749f21e3982) · MIT，见 [许可证](src/android/app/src/main/assets/cores/FREEHAND-LICENSE) 和 [附带声明](src/android/app/src/main/assets/cores/THIRD_PARTY_NOTICES.md) |
| Pi 1.10.0 | [Earendil Pi](https://github.com/earendil-works/pi/tree/v1.10.0) · MIT，见 [Pi 许可](tools/pi/pi.LICENSE)；TypeBox 的 MIT 声明保留在 [打包入口](src/android/app/src/main/assets/cores/pi.mjs) 头部 |
| Python 3.12.16 | [CPython](https://github.com/python/cpython/tree/v3.12.16) · [PSF 及相关声明](docs/licenses/CPython.txt)，含标准库与 MCP 使用的 logging 模块 |
| Node.js 22.23.5 | [Node.js](https://github.com/nodejs/node/tree/v22.23.5) · [MIT 与附带依赖许可](https://github.com/nodejs/node/blob/v22.23.5/LICENSE) |
| 运行库和数据 | [Alpine aports](https://gitlab.alpinelinux.org/alpine/aports/-/tree/3.21-stable/main) 中的 musl、OpenSSL、ICU、zlib、GCC 运行库等；[下载锁](tools/dependencies.json) 记录归档、提取项及软件包许可字段。基础归档只提取运行依赖和 CA 证书，不内置独立系统。GCC 组件另见 [Runtime Library Exception](https://www.gnu.org/licenses/gcc-exception-3.1.html) |

## Android 依赖与构建工具

- [rclone](https://github.com/rclone/rclone)（MIT）、[Tailscale](https://github.com/tailscale/tailscale)（BSD-3-Clause）及依赖：通过 [Go 模块](deps/rclone-mobile/go.mod) 和 [go.sum](deps/rclone-mobile/go.sum) 固定，由 gomobile 生成绑定。公开仓库不提交来自已安装应用的 DEX 或重封装 AAR。
- [RealTimeCutVADLibraryForAndroid 1.0.5](https://github.com/helloooideeeeea/RealTimeCutVADLibraryForAndroid) · MIT，含 ONNX Runtime、WebRTC 音频处理及 Silero VAD，参阅上游声明。
- [Gradle Wrapper 8.13](https://github.com/gradle/gradle/tree/v8.13.0/gradle/wrapper) · Apache-2.0。Gradle 发行包及 Wrapper 的 SHA-256 可在 [官方校验页](https://gradle.org/release-checksums/) 查询。
- cppjieba、KaTeX、AndroidX、Kotlin、Shizuku 等原有 Android 库及资源见 [OpenMinis 依赖表](docs/OPENMINIS_LICENSES.md)。依赖声明以 [Android 构建文件](src/android/app/build.gradle.kts) 为准。

## Execution profiles (56)

Adapted from Microsoft FreeHand 0.1.5 runtime (MIT, Copyright Microsoft Corporation; upstream main 5f69ac95) and Pi Coding Agent 1.10.0 (MIT, Copyright 2026 Earendil Inc.). See [profile notes](docs/CORE-PROFILES.md), [FreeHand license](src/android/app/src/main/assets/cores/FREEHAND-LICENSE) and [Pi license](tools/pi/pi.LICENSE).
