<p align="center">
  <img src="docs/brand/2agent.png" width="100" height="100" alt="2Agent 图标">
</p>

<h1 align="center">2Agent</h1>

> [下载 1.16.13（63）· Android ARM64](https://github.com/kktwo2923-creator/2Agent/releases/tag/v1.16.13) · [升级说明与已知问题](docs/RELEASE-63.md) · [网络与输入栏更新](docs/RELEASE-59.md) · [扩展中心](docs/EXTENSIONS.md) · [三核心](docs/CORE-PROFILES.md)
>
> 使用测试签名，应用 ID 为 `com.ktwo.a2agent`。可覆盖同签名的 57–62；与 54 独立安装，不自动迁移旧版数据。请先备份，勿卸载旧版。

<p align="center">在同一个 Android 对话中切换 Minis、FreeHand 和 Pi，继续使用原来的模型、记录和工作目录。</p>

<p align="center">
  <a href="LICENSE"><img src="https://img.shields.io/badge/License-GPL--3.0--only-2758D9.svg" alt="GPL v3"></a>
  <img src="https://img.shields.io/badge/Android-8.0%2B-218862.svg" alt="Android 8.0 及以上">
  <img src="https://img.shields.io/badge/ABI-arm64--v8a-374151.svg" alt="arm64-v8a">
  <a href="CHANGELOG.md"><img src="https://img.shields.io/badge/version-1.16.13%20(63)-6254DD.svg" alt="1.16.13 (63)"></a>
</p>

<p align="center"><strong>简体中文</strong> · <a href="README.en.md">English</a> · <a href="BUILDING.md">源码构建</a> · <a href="CHANGELOG.md">更新记录</a> · <a href="SECURITY.md">安全说明</a></p>

2Agent 是基于 [OpenMinis 1.16](https://github.com/OpenMinis/OpenMinis/tree/91901db77349579890c2449d607a19e93caf5274) 开发的 Android AI 助手。你可以在手机上用自然语言处理文件、调用设备工具、连接 MCP 服务，或让不同的 Agent 核心接续同一项任务。应用不附带模型账号，需自行配置服务商。

## 三个核心，共用一个对话

| 核心 | 运行方式 | 工具调度 |
| --- | --- | --- |
| **Minis** | 默认的 Kotlin 原生循环 | 支持并行调用和读写顺序控制 |
| **FreeHand** | Python 运行 Microsoft FreeHand 0.1.5 runtime（上游 main `5f69ac95`）的 `Agent.run_turn()` | 逐项向宿主请求工具 |
| **Pi** | Node.js 运行 Pi Agent Core 1.10.0 的 `runAgentLoop()` | 按调用顺序等待宿主回执 |

核心决定下一步请求模型、使用工具还是结束。Android 宿主负责模型连接、流式输出、对话持久化、上下文压缩、权限确认与用量统计。切换核心不会替换模型，也不需要复制聊天记录。外部核心接入的是调度循环，不是两套完整的命令行客户端。

## 快速开始

1. 使用 **ARM64、Android 8.0（API 26）或更高版本** 的设备。按 [构建指南](BUILDING.md) 生成并安装 APK，应用 ID 为 `com.ktwo.a2agent`。
2. 在设置中添加模型服务商，选择模型，先用默认的 Minis 核心发送消息。
3. 如需运行命令、交互终端或外部核心，准备支持 `su` 和私有挂载的 Root 环境。在 **设置 → 存储 → 手机工作目录** 中检测运行环境。
4. 打开聊天右上角 **⋮ → 核心与运行环境**，点击 **自检双核心**。测试使用本地模拟回复，不请求在线模型。等待当前任务结束后，选择要使用的核心并点击 **应用**。

> **Root 不是聊天的前提。** Android Chroot 使用手机自己的 `/system/bin/sh` 和系统工具。Root 只负责准备运行环境，执行任务前会降至应用 UID。若授权或目录保护无法建立，命令会停止，不会自动重放，也不会降级到 PRoot。

## 文件与权限

- **手机目录**：首次建目录前已获所有文件访问权限时，优先使用 `Documents/2Agent/<会话 ID>/`；否则优先使用应用专属 Documents 目录。切换权限不会自动搬移已有会话文件。
- **路径**：脚本使用相对路径或 `$MINIS_WORKSPACE`。文件工具兼容 `/var/minis/workspace/`；`minis://` 仅用作应用内资源链接。没有独立 Linux 系统镜像，不要假设存在 `apk`、`apt`、`pip` 或 `npm`。
- **删除保护**：受保护目录在新 Shell 中只读。原生文件工具可在有写权限的目录中新建和追加；替换原文件前按策略确认。回收站启用时尝试保存旧内容。更改保护设置后请重新打开已有终端。
- **数据流向**：模型请求会传给你选择的服务商，MCP 调用会传给相应服务。请勿将令牌、私人文件或未经脱敏的诊断日志发到公开 Issue。

## 开发

```bash
git clone https://github.com/kktwo2923-creator/2Agent.git
cd 2Agent
node tools/bridge.test.mjs
```

上面的测试需要 Node.js 22.19+ 和 Python 3.12，不依赖手机、Root 或模型密钥。Android 构建还需要 SDK、NDK、Go 和交叉编译工具链，详见 [BUILDING.md](BUILDING.md)。

| 目录 | 内容 |
| --- | --- |
| [`src/android`](src/android) | Android 工程、Kotlin/Compose 界面、原生助手和测试 |
| [`src/shared`](src/shared) | 共用数据、规则和手册源文件 |
| [`tools`](tools) | 开发工具、依赖校验、解释器入口和 MCP 源码 |
| [`deps/rclone-mobile`](deps/rclone-mobile) | 备份与网络组件的 Go 绑定 |
| [`docs`](docs) | 设计、验证、上游许可和构建快照 |

## 项目沿革与许可

本仓库原名 **Pi-Agent**。旧的 Aether 路线保存在 [`legacy/pi-agent`](https://github.com/kktwo2923-creator/2Agent/tree/legacy/pi-agent)，原开发分支 [`feat/2agent-minis`](https://github.com/kktwo2923-creator/2Agent/tree/feat/2agent-minis) 仍可查阅。当前 `main` 为 OpenMinis 路线的 Android 三核心版本，不能据此推断旧版包可直接覆盖安装。

本项目按 [GNU General Public License v3.0](LICENSE)（`GPL-3.0-only`）发布，不提供任何担保。第三方组件保留各自的版权与许可，详见 [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md)。欢迎阅读 [贡献指南](CONTRIBUTING.md) 后提交改进。
