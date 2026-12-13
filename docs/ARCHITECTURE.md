# 核心调度与运行环境

[首页](../README.md) · [验证记录](VERIFICATION.md)

每个聊天记录自己的核心选择。当前轮结束前不能换核心，避免同一个工具批次跨引擎执行。消息、历史、压缩与模型调用只由宿主管理。

~~~mermaid
flowchart TD
    A[聊天会话] --> B{核心选择}
    B --> C[Minis · Kotlin]
    B --> D[FreeHand · Python]
    B --> E[Pi · Node.js]
    D <--> F[CoreWire · NDJSON]
    E <--> F
    C <--> G[Android 宿主]
    F <--> G
    G --> H[服务商与流式输出]
    G --> I[权限确认与工具]
    I --> J[Android Chroot / PTY]
    I --> K[文件、MCP 与设备能力]
~~~

### 外部循环

1. 宿主发送 start 帧和可用工具名，等待 model。
2. 服务商返回时，宿主保留完整回答和参数，向核心传递调度所需的信息。核心以 tool 帧按顺序认领调用 ID，Android 逐项核验后执行。
3. 宿主返回 result，再等待 model；无工具时收到 done 即结束。错误 ID、超时或子进程中断均停止本轮，不自动重放工具。

代码入口：[ChatCore.kt](../src/android/app/src/main/java/com/openminis/app/ui/chat/ChatCore.kt)、[CoreWire.kt](../src/android/app/src/main/java/com/openminis/app/ui/chat/CoreWire.kt)、[核心脚本](../src/android/app/src/main/assets/cores)。

### 存储保护

宿主在新命令开始前传递目录计划。助手在私有挂载空间创建只读视图，检查目录身份和只读标记。若单目录保护失败，尝试仅对本次进程的外部存储使用保守只读视图；不能保证只读时拒绝启动。不会为了解决 FS-02 关闭用户设置。旧终端需重新打开。

[原生助手](../src/android/app/src/main/cpp/minis_chroot.c) · [目录计划](../src/android/app/src/main/java/com/openminis/app/sandbox/StoragePlan.kt) · [文件保护](../src/android/app/src/main/java/com/openminis/app/fileguard)

### 故障排查

| 提示 | 先检查 |
| --- | --- |
| SU | su 是否可用，授权请求是否超时 |
| NS | 系统是否支持私有挂载，初始化或降权能否完成 |
| FS-02 | 只读视图或握手是否建立，外部目录是否已失效 |
| FS-RO | 目标本身是只读目录，不能替换其中的文件 |
| IPC | 本地进程、标准流或终端握手是否正常 |

兼容模式不等于 PRoot。没有 PID 命名空间时，监管者仅负责自己启动或接管的子进程。
