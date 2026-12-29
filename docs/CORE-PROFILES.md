# 2Agent 1.16.6（56）· 三核心执行指令与聊天框

聊天右上角菜单 → 核心与运行环境 → 选择核心并应用。结束正在执行的任务或压缩后再切换。会话内的消息、模型、工作目录、SOUL、技能开关、记忆和 MCP 均由宿主管理。没有新增全局人格，也不写入用户 SOUL。选择会随聊天记录保存。

## 到底切换什么

| 核心 | 执行指令 | 上下文 |
| --- | --- | --- |
| Minis | 保留 55 的宿主提示构造，不加专属文段 | 原生压缩、裁剪、卸载 |
| FreeHand | 自主分步执行、按需整理上下文、关键进度和交付验证 | 本轮可以主动折叠或恢复旧的长工具结果；手动及宿主自动压缩用工作检查点模板 |
| Pi | 读取项目规范和相关技能、定位代码、精确编辑、看差异和做验证 | 压缩保留源码路径、符号、版本、测试及阻塞项，区分构建与发布 |

HostAgent 调度使用 Python FreeHand 0.1.6 runtime（上游 main `e8dfbed`），Pi 使用 Node pi-agent-core 1.11.0。模型调用仍然只在 Android：`ChatViewModel.buildSystemPrompt()` 在人格与公共环境说明之间加入 `CorePrompts.section()`；后续保留动态技能、MCP、记忆及运行信息，OAuth 前缀独立处理。不会把完整提示、历史或用户密钥交给外部循环。`generateCompactSummary()` 选择对应的检查点指令；已有摘要仍是过往记录，不是自动恢复旧任务的授权。子代理不追加主聊天的专属指令或工具。

## FreeHand 上下文的实际能力

仅 FreeHand 主聊天在工具清单中得到 `freehand_context`。是否调用由模型决定，不是每句话都强制执行。

- `status`：上一请求估算量、上下文窗口和候选结果编号，最多列出 24 条。不重发完整输出。Responses 的 `call_id|item_id` 以 `call_id` 选择；模型请求仍保留原始配对关系。
- `compact`：本次选 1–12 个不同编号，附 1–800 字符的事实摘要，整轮最多 64 项。摘要是正常助手工具调用的参数，视为聊天内容而非系统指令。只折叠确认后仍是同一个对象的旧长文本；受支持的来源为 `file_read`、`shell_execute`、`browser_use`。保留最近两批；不处理用户正文、错误结果、图片、审批、已卸载占位、混合载体及配对不完整的结果。收益阈值为局部估算，不保证端到端节省或加速。
- `restore`：解除本轮主动折叠。结束、停止或新一轮后不复用本轮折叠。普通宿主裁剪和自动压缩仍独立生效，包括已经被宿主卸载或压缩的内容；不能用 restore 逆转它们。没有让模型任意改写历史文件。动作本身仍按普通工具显示和留存，不能把秘密或内部推理放入摘要。

## 上游依据

- [Microsoft FreeHand v0.1.5](https://github.com/microsoft/FreeHand/blob/50ffa8842478ff61982d1b2b543fe8486412566c/src/freehand/prompt.md) 的 prompt、进度与 compaction 模板，MIT；prompt Git blob `b4af8931f984fed93caad3b2d1dcc92b593b649a`。提示与模板来自 v0.1.5；运行时同步上游 main `e8dfbed`（0.1.6 Preview：包含 keep-alive 停滞超时、图像快照与传输修复、跨地址 TCP 超时、拒绝重定向到非配置端点、invalid_prompt 不重试、压缩回退修复、预算未知时停止、API key 校验等），不再宣称与 tag 逐字节相同。旧 2Agent 分支中的 `prompt.md` 是另一个适配版，不能照用它的 Alpine、工具限制和可写 transcript 假设。
- [Pi coding agent 1.11.0](https://www.npmjs.com/package/@earendil-works/pi-coding-agent/v/1.11.0) 的 `dist/core/system-prompt.js`、read / edit / write 工具指南及压缩格式，MIT。发行包按 npm SHA-512 校验。保留执行原则，按安卓真实工具和权限改写，不假设装有完整 Pi CLI、桌面扩展或文档路径。许可见 `assets/cores/FREEHAND-LICENSE`、`assets/cores/THIRD_PARTY_NOTICES.md` 和 `tools/pi/pi.LICENSE`。
- [Maple Code 参考版本](https://github.com/FengQiuFQ/Maple_Code/tree/f46198f93b214153d5f735037973fa02f7035ade) 的 `AgentChatInputBar`、`ChatMessageItem` 和 MIUIX 配色。以 2Agent 现有 Compose 组件重做绘制层，未拷贝品牌资产、引入新 UI 库或变更导航。24dp 输入框、柔和的焦点/录音描边、32dp 蓝色发送/停止圆面保留原 38dp 交互区域、浅深色中性气泡（22/4dp）。保留原有玻璃效果开关、低版本实色降级、上下文压力提示、消息搜索、长按和键盘操作。预览 HTML 只模拟颜色与状态，不是 APK 截图。

## 自定义内置提示词

设置 → Agent Runtime → 内置提示词（`minis://settings/core-prompts`）可以分别编辑三个内核的**完整内置提示词**（内核专属文段 + 共享的 Android 宿主提示词），默认值就是项目默认提示词（按全部功能开启渲染）：

- Minis：默认是宿主 Android 提示词（Minis 内核不另加专属文段）。
- FreeHand：默认是 `[2Agent execution profile: FreeHand]` 文段 + 宿主 Android 提示词。
- Pi：默认是 `[2Agent execution profile: Pi]` 文段 + 宿主 Android 提示词。

宿主提示词 `CorePrompts.hostPrompt()` 已从 `ChatViewModel.buildSystemPrompt()` 移出，编辑页显示的默认内容与实际发送的一致；浏览器 / 记忆 / 委派 / user_ask 开关只影响未自定义时的项目默认文本。修改保存在本机 `minis_core_prompts` SharedPreferences，保存后只替换所编辑内核的整段内置提示词，人格（SOUL.md）、技能、MCP、记忆与运行信息仍由宿主追加；子代理（helper）不使用主聊天的覆盖内容；从下一轮对话起生效。「恢复默认」会删除该内核的覆盖项，回到项目默认提示词。
