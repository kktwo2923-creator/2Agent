# Agent 群组（Grok-Bot 风格多 Agent 协作）

分支：`feat/agent-groups`

目标：在 2Agent 的 Android 单机架构里加入「Agent 群组」——多个已有子代理像群聊成员一样共同推进一个目标，而不是传统父代理调用一次性子代理任务。参考 `dsh-grok-bot` 群聊层的产品形态，但基础设施保持在宿主侧、可离线运行、可测试。

## 与现有子代理的区别

| 维度 | 传统子代理（`subagent_task`） | Agent 群组 |
| --- | --- | --- |
| 关系 | 父代理派发一次性任务，子代理完成后回传结果 | 多个平级成员共享一个群目标、共同对话历史 |
| 路由 | 由父代理一次选定一个子代理 | 显式路由模式 + `@成员` 动态交接 |
| 上下文 | 子代理独立会话，父代理只看到结论 | 群共享目标 / 备忘录 / 任务看板 / 群对话 |
| 控制 | 父代理等待或后台回调 | 每轮有交接上限、预算闸门、暂停/继续/停止 |
| 入口 | 主对话里的工具调用 | 独立群组房间（后续接入 UI / DB / 模型调用） |

## 参考功能映射

来自 `ABC144321/dsh-grok-bot`（Grok-Bot 风格群聊层）：

| 参考能力 | 2Agent 实现位置 | 状态 |
| --- | --- | --- |
| 2–6 个 Bot 的常驻群聊 | `AgentGroupLimits` + `AgentGroup.members` | 核心模型完成 |
| 路由模式：智能 @ / 依次 / 圆桌 / 主持人 | `GroupRoutingMode` + `AgentGroupEngine.startTurn/afterReply` | 核心完成 + 单测 |
| `@成员` 交接、有界次数 | `parseMentions` + `handoffLimit` | 核心完成 + 单测 |
| 共享群目标 | `AgentGroup.goal` + `speakerPrompt` | 核心完成 |
| 群备忘录（高优先级长期设定） | `AgentGroup.memo` + prompt | 核心完成 |
| 任务看板（待办 / 进行中 / 已完成） | `GroupTask` + `putTask/moveTask/assignTask` | 核心完成 |
| 每日 / 每月 / 总额预算 | `GroupBudget` + `charge` + `budgetStopReason` | 核心完成 + 单测 |
| 搜索与 Markdown 导出 | `searchMessages` + `exportMarkdown` | 核心完成 + 单测 |
| 一键角色模板 | `AgentGroupTemplates` | 核心完成 |
| 存储 / UI / 调度 / 花费展示 | `AgentGroupCodec`；存储与 ViewModel 接入待下一步 | 部分完成 |

## ROST / ROSTR 评估结论（不替换）

评估对象：`diamitani/rostr`（`rostr-core`）与 `diamitani/rostr-agent`（2026-12 拉取）。

观察到的事实：

- `rostr` 仓库约 1,525 行 Python（`pal/npao/ragdal/hub`），唯一运行依赖是 `pyyaml`；本质是关键词规则式的「意图分类 / 阶段打分 / 来源分级」工具库，源码里没有模型调用、工具执行、会话或网络传输。
- 自带测试 43 个，当前 42 通过、1 失败（`TestIntegration.test_full_pipeline`：`allocation.agent` 为 `None`）。
- `rostr-agent` 是演示型技术栈组合：Next.js 15 + Vercel AI SDK + `pydantic-deep` + AWS Bedrock，面向桌面/服务端，依赖 Node/Python 云运行时；不兼容 Android Kotlin + 内置受限 Python 的离线架构。
- ROSTR 核心不解决群聊路由、`@提及`、交接上限、群任务看板等需求；它解决的是服务端工作流编排的启发式分类，现有 2Agent 的三核心运行时不依赖它。

结论：**不把现有实现或运行时替换为 ROST/ROSTR**。收益不足以抵消依赖、体积、云服务耦合和架构不兼容；仅保留其「任务看板 / 阶段化」思想作为设计参考（已体现在任务看板与群目标中）。若后续要在服务端做知识沉淀，可单独评估其 RAG/Hub 思路，而不是引入 Android 客户端。

## 模块设计（纯 Kotlin，零 Android / 网络依赖）

目录：`src/android/app/src/main/java/com/openminis/app/agent/groups/`

### `AgentGroupModels.kt`

- `AgentGroupLimits`：2–6 成员、名称/目标/备忘录/任务长度、最多 6 次交接、消息与 prompt 截断上限。
- `AgentGroup`：房间元数据（不直接内嵌消息，避免改目标/任务时重写整段对话）。
- `GroupMember`：只存 `SubAgentDefinition.id` 与群内职责，身份/模型来自现有子代理名单。
- `GroupBudget` + 花费字段：`totalUsd / dailyUsd / monthlyUsd`，`dayKey/monthKey` 由宿主传入，便于时区处理与测试。
- `GroupTurnState`：当前轮队列、已发言集合、交接计数、主持人收口标记、停止原因。
- `GroupMessage` / `GroupTask` / `GroupTemplate` + `AgentGroupTemplates`（功能开发 / 发布评审 / 资料调研 / 内容撰写）。

### `AgentGroupEngine.kt`

- `parseMentions`：按名单最长名称优先、大小写不敏感、支持含空格名称（如 `General Sub Agent`）、中文标点边界、忽略邮箱地址；`@everyone` / `@all` 展开为在座成员；未知 mention 单独返回。
- 路由：
  - `MENTION`：用户 mention 指定发言人，未 mention 走主持人/首位成员；成员回复中的 `@` 交接受 `handoffLimit` 限制，不重复叫已发言成员。
  - `ROUND_ROBIN`：所有可用成员按席位顺序各发言一次，忽略 mention 改道。
  - `PANEL`：同样全员各发言一次，但提示词要求独立判断而非相互接话。
  - `MODERATED`：主持人先开场并可 `@` 专家，专家完成后自动回到主持人收口；收口回合不再派活。
- 预算：`budgetStopReason` 在每次模型调用前检查；`charge` 处理跨日/跨月重置、忽略负数 / NaN；达到上限即停并给出原因。
- 任务看板：`putTask / moveTask / assignTask`；标题 trim、长度与数量上限校验。
- `speakerPrompt`：注入群目标、备忘录、任务看板、最近对话尾部（有字符预算）、成员名单与当前模式要求；以「你是群成员 X」限定身份。
- `exportMarkdown` / `searchMessages`：导出含目标、备忘录、看板与对话（带每条花费）；搜索跳过系统消息。
- 所有状态更新都是不可变 copy，宿主可安全地保存快照。

### `AgentGroupCodec.kt`

- `encodeGroup/decodeGroup`、`encodeMessages/decodeMessages`；带 `version` 字段。
- 解码失败返回 `null`，不做半加载：成员数量、交接上限、成员 id 重复、任务/预算/消息形状都会校验；未知版本拒绝。
- 消息日志与房间元数据分开存储，便于追加与分页。

## 安全与成本边界

- 群组只存 `SubAgentDefinition.id`，不复制系统提示、密钥或模型凭据；模型调用仍由宿主按现有会话/权限机制发起。
- 群目标、备忘录、任务、历史消息作为提示词数据块输入，成员只能以自身身份发言；不会自动获得其他工具权限或绕过确认。
- 预算按「调用前检查 + 调用后记账」两步执行；即使模型返回异常费用，负值/NaN 不会回退已花费额度。
- 提示词只截取最近对话（默认 12,000 字符），避免群聊历史无限膨胀 token。
- 所有路由与预算控制都是确定性纯函数，可在无 Android 设备、无网络的环境单测。

## 验证

```
# 独立 Kotlin 编译器 + JUnit4 + org.json 验证（当前机器无 Android SDK）
AgentGroupEngineTest: 17 tests, OK
```

测试覆盖：@ 解析（中文/含空格名/大小写/邮箱/前缀/所有人）、四种路由、交接上限、主持人收口、预算跨日/跨月重置与止损、任务看板、提示词与历史截断、导出/搜索、模板、编解码往返与损坏数据拒绝。

## 下一步接入（按里程碑）

1. **持久化**：`AgentGroupStore`（SharedPreferences 或 Room 表）保存 `AgentGroup` 与消息日志，接入备份/恢复；按会话 id 建立群组索引。
2. **调度接入**：群组聊天的 ViewModel 循环：用户消息 → `startTurn` → 对 `nextSpeaker` 解析子代理模型/会话并调用现有模型链路 → `charge` → `afterReply` → 继续直到队列为空；复用现有停止 / 恢复 / 前台限制。
3. **工具**：为群主或群成员提供 `agent_group_*` 工具（查看看板、更新任务、呼叫成员），写操作受 `handoffLimit` 与预算约束。
4. **UI**：群组列表与模板创建（从子代理名册选成员/主持人/路由/预算）、群聊气泡显示发言人标签与每条花费、群目标/备忘录编辑、任务看板、搜索/导出、每群用量统计。
5. **测试**：ViewModel 层编排测试、数据库迁移/备份测试、进程重建恢复测试；CI 接入群组单测。
