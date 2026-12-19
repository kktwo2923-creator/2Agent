# Agent 群组（Grok-Bot 风格多 Agent 协作）

分支：`feat/agent-groups`

目标：在 2Agent 的 Android 单机架构里加入「Agent 群组」——多个已有子代理像群聊成员一样共同推进一个目标，而不是传统父代理调用一次性子代理任务。参考 `dsh-grok-bot` 群聊层的产品形态，基础设施保持在宿主侧、可离线运行、可单测。

当前状态：**第一版端到端可用**（模型调用 + 持久化 + 群聊界面 + 设置入口），已完成第二轮复核、第三/四轮性能与缓存优化，以及 UI/UX 审核修复。

## 与现有子代理的区别

| 维度 | 传统子代理（`subagent_task`） | Agent 群组 |
| --- | --- | --- |
| 关系 | 父代理派发一次性任务，子代理完成后回传结果 | 多个平级成员共享一个群目标、共同对话历史 |
| 路由 | 由父代理一次选定一个子代理 | 显式路由模式 + `@成员` 动态交接 |
| 上下文 | 子代理独立会话，父代理只看到结论 | 群共享目标 / 备忘录 / 任务看板 / 群对话 |
| 控制 | 父代理等待或后台回调 | 每轮有交接上限、token 预算闸门、暂停/继续/停止 |
| 入口 | 主对话里的工具调用 | 设置 › Agent 群组 的独立群组房间 |

## 参考功能映射

来自 `ABC144321/dsh-grok-bot`（Grok-Bot 风格群聊层）：

| 参考能力 | 2Agent 实现位置 | 状态 |
| --- | --- | --- |
| 2–6 个 Bot 的常驻群聊 | `AgentGroupLimits` + `AgentGroup.members` + 群组列表 | 完成 |
| 路由模式：智能 @ / 依次 / 圆桌 / 主持人 | `GroupRoutingMode` + `AgentGroupEngine.startTurn/afterReply` | 完成 + 单测 |
| `@成员` 交接、有界次数 | `parseMentions` + `handoffLimit` | 完成 + 单测 |
| 共享群目标 / 群备忘录 | `AgentGroup.goal/memo` + `speakerPrompt` | 完成 + 设置界面 |
| 任务看板（待办 / 进行中 / 已完成） | `GroupTask` + `putTask/moveTask/assignTask/removeTask` | 完成 + 看板界面 |
| 每日 / 每月 / 总额预算 | `GroupBudget`（USD + token）+ `chargeUsage` + `budgetStopReason` | 完成 + 单测 |
| 群聊界面 | `ui/groups/AgentGroupChatScreen` + ViewModel | 完成 |
| 流式回复 / 停止 / 暂停 | `AgentGroupOrchestrator` + `ProviderGroupMemberRunner` | 完成 |
| 存储 | `AgentGroupFileStore`（JSON 原子写入） | 完成 + 单测 |
| 搜索与 Markdown 导出 | `searchMessages` / `exportMarkdown` | 核心完成（界面暂未暴露导出） |

## ROST / ROSTR 评估结论（不替换）

评估对象：`diamitani/rostr`（`rostr-core`）与 `diamitani/rostr-agent`（2026-12 拉取）。

- `rostr` 仓库约 1,525 行 Python（`pal/npao/ragdal/hub`），唯一运行依赖是 `pyyaml`；本质是关键词规则式的「意图分类 / 阶段打分 / 来源分级」工具库，源码里没有模型调用、工具执行、会话或网络传输。
- 自带测试 43 个，当前 42 通过、1 失败（`TestIntegration.test_full_pipeline`：`allocation.agent` 为 `None`）。
- `rostr-agent` 是演示型技术栈组合：Next.js 15 + Vercel AI SDK + `pydantic-deep` + AWS Bedrock，面向桌面/服务端，依赖 Node/Python 云运行时；不兼容 Android Kotlin + 内置受限 Python 的离线架构。
- ROSTR 核心不解决群聊路由、`@提及`、交接上限、群任务看板等需求。

结论：**不把现有实现或运行时替换为 ROST/ROSTR**，仅保留其「任务看板 / 阶段化」思想。若你的 ROST 指另一个仓库，给出地址可再评估。

## 模块设计

### 纯 Kotlin 核心（`src/main/java/com/openminis/app/agent/groups/`）

- `AgentGroupModels.kt`：限额、枚举、群组/成员/任务/预算/消息/回合状态、4 套模板。`GroupBudget` 同时支持 USD 与 token 上限；`GroupMessage` 记录 token、模型标签与花费。
- `AgentGroupEngine.kt`：
  - `parseMentions`：最长名称优先、大小写不敏感、含空格名称、中文标点边界、忽略邮箱；`@everyone/@all`。
  - 四种路由：`MENTION` / `ROUND_ROBIN` / `PANEL` / `MODERATED`（主持人开场→专家→收口）。
  - 交接上限、预算闸门、任务看板、提示词构建（目标 / 备忘录 / 成员名单等稳定内容在 `SpeakerPrompts.system`，看板 / 轮次 / 最近 12,000 字符对话 / 本轮要求动态放在 `user`；`speakerPrompt` 仍返回拼接结果）、搜索与 Markdown 导出。
  - `chargeUsage` 同时记录 USD 与 provider 上报的 token；跨日/跨月窗口重置；负值/NaN/∞ 不会退回额度。
- `AgentGroupRules.kt`：创建/编辑群组的集中校验（名称、目标、备忘录、成员 2–6 且不重复、主持人必须入群、交接 0–6、预算清洗），以及无 usage 时的保守 token 估算（ASCII 4 字符≈1 token，非 ASCII 1 字符≈1 token）。
- `AgentGroupCodec.kt`：版本化 JSON 编解码；旧版本没有 token 字段的群组/消息按 0 加载；损坏数据返回 `null`。
- `AgentGroupStore.kt` / `AgentGroupFileStore.kt`：`filesDir/agent-groups/group-<id>.json` 与 `messages-<id>.json`。群元数据原子重命名写入；消息日志是追加式 NDJSON + 进程内缓存，单条追加 O(1)（不再每次重写整段数组），超过 2,000 + 200 水位才压缩回 2,000；兼容旧数组文件并在首次读取时迁移，旧文件损坏改名 `.corrupt`，截断尾行自动隔离恢复。非法 id/损坏/异名/临时文件忽略。
- `AgentGroupOrchestrator.kt`：一轮协作编排。写入用户消息 → `startTurn` → 对每个 `nextSpeaker` 调用 runner（传入稳定 system + 动态 user prompt；流式回调 / 单次 180 秒超时 / 取消 / 异常收口）→ `chargeUsage` 保存 → 写入成员消息与 `@` 提及 → `afterReply` 直到队列空、预算停、错误、取消或单轮 24 次调用上限。回合内维护本地追加式 transcript 视图，避免每个发言人重复从存储复制整段历史。同群并发发送用 `active` 集合拒绝；用户取消会持久化「本轮已中断」并清理运行状态。
- `ProviderGroupMemberRunner.kt`：按子代理定义解析模型（固定 Model Group 优先 → 用户默认主组 → 任意可用条目），用稳定 UUID（`group:speaker`）作为 session id 保持会话头/提示缓存稳定；system 只放该成员跨轮稳定的身份/职责/目标/备忘录/名册与 instructions，跨轮缓存命中更高；流式收集文本与 usage；没有 usage 帧时回退字符估算；每次最多 4,096 输出 token。

### Android 界面与调度（`src/main/java/com/openminis/app/ui/groups/`）

- `AgentGroupsViewModel.kt`：群组列表加载/刷新、从模板创建（校验失败把错误回传对话框）、删除。
- `AgentGroupsScreen.kt`：设置 › Agent 群组 列表；模板创建对话框（模板 / 名称 / 目标 / 备忘录 / 路由 / 2–6 成员 / 主持人）；空状态与删除确认。
- `AgentGroupChatViewModel.kt`：房间加载、发送/停止/暂停（先 `cancelAndJoin` 等当前回合落盘再保存 PAUSED，避免状态竞争）、旋转屏幕时保留进行中的流式状态、编辑设置、任务看板增删/循环状态、导出 Markdown；流式增量按 60ms / 240 字符合并发布，避免每个 token 触发整屏重组，并在成员消息落库时清掉流式气泡避免重复。
- `AgentGroupChatScreen.kt`：群聊房间：顶栏（暂停/恢复、任务看板、设置）、目标/用量/成员摘要条、用户与成员气泡（发言人、职责、模型、token）、系统提示、流式气泡、输入栏（运行中显示停止按钮）；群组设置对话框（名称/目标/备忘录/路由/交接滑块/token 预算/成员/主持人，保存错误就地显示）；任务看板对话框（点击循环 待办→进行中→已完成、删除、上限 50 禁用添加）。
- 导航：`Routes.AGENT_GROUPS` / `Routes.AGENT_GROUP_CHAT`；设置首页 Agent Runtime 区新增「Agent 群组」行；平板分栏中群组页面按全宽页面处理。

## 使用方式

1. 先在 设置 › 子代理 配置至少 2 个子代理（各自可选模型组与 instructions）。
2. 入口：设置 › Agent 群组，或聊天右上角「…」› Agent 群组；点右下角 +（或空态「新建群组」），选模板或自定义，调整成员/主持人/路由后创建。
3. 在群聊房间发送消息：
   - 智能 @ 路由：消息中 `@成员名` 指定发言；未指定时由主持人/首位成员开场；成员回复里的 `@` 会在交接次数上限内继续排队。
   - 依次发言：全员按席位各发言一次。
   - 全员圆桌：全员独立判断，不互相接话。
   - 主持人主导：主持人开场并按需 `@` 专家，专家完成后主持人收口给结论。
4. 顶栏可暂停/恢复群组；暂停会先停止当前回合并等待落盘。设置里可设 token 预算（总量/每日/每月），达上限自动停止并写入系统提示。
5. 任务看板由用户维护；每轮提示会把目标、备忘录和看板注入给所有成员。

## 安全与成本边界

- 群组只保存子代理 `id`，不复制系统提示、密钥或模型凭据；模型调用仍由宿主凭 `ProviderRepository` 解析并即时取凭证。
- 群成员在本版本**纯文本协作，不提供工具**：可讨论、评审、给方案，但不会自动获得 shell / 文件 / 浏览器等副作用工具，也不绕过主对话的确认机制。需要落地的改动仍在主对话完成。
- 群目标、备忘录、任务、历史消息作为提示词数据块输入，每条消息最多 12,000 字符，提示词只截取最近 12,000 字符历史，避免无限膨胀。
- token 预算在每次模型调用前检查，调用后立即按上报 usage 记账（缺失时保守估算）；即使模型/网络返回异常数值也不会负向回退额度。
- 单群同一时间只允许一个回合；单次模型调用 180 秒超时；单轮最多 24 次发言；任何异常或空回复都会停止当前轮并记录系统提示，不会静默卡死。
- 文件写入先写 `.tmp` 再重命名；id 做路径安全校验；坏文件不阻塞其他群组加载。

## 第二轮复核与优化记录

第一版提交后逐文件复核，修复/优化了以下问题：

1. **旋转屏幕清空运行状态**：`open()` 会在重组时重新执行；新增守卫，当同一群组仍有进行中的回合时不再重置流式状态。
2. **暂停与进行中回合竞争**：原先暂停只改状态、当前回合继续跑，且取消回调可能把旧状态写回。新增 `pause()`：先 `cancelAndJoin()` 等回合取消写盘完成，再保存 PAUSED 并刷新消息。
3. **设置保存错误不可见**：校验失败时错误原先只写到底层提示条（被弹窗遮住）。`onSave` 现在把错误回传给对话框本地展示，成功才关闭。
4. **列表返回后数据陈旧**：列表页改为进入组合时 `refresh()`，从房间返回后能看到改名、token 消耗与任务变化。
5. **无 usage 时预算失真**：部分中转流不返回 usage 帧，tokens 会一直是 0。新增 `AgentGroupRules.estimateTokens` 保守估算并在 runner 中回退，附单测。
6. **流式滚动抖动**：不再每个 delta 都滚动，按 200 字符节流，且只在用户位于底部附近时跟随。
7. **模板选择与名单异步到达**：名单加载完成后按当前模板重建成员，而不是固定使用初始模板。
8. **任务看板越界**：看板显示 `n/50`，达到上限禁用添加，避免先提交再报错。
9. **界面图标重复**：设置页 Agent 群组行改用 Forum 图标，与子代理行的 Groups 区分。

## 第三轮：性能与流式体验优化

1. **消息日志追加式存储**：原先 `appendMessage` 每次读取并重新编码整段 JSON 数组，房间越满越慢（O(n) 写放大）；现在 NDJSON 逐行追加 + 内存缓存 + 水位压缩（每约 200 条才做一次 O(n) 压缩），单条追加 O(1)。保留旧数组格式自动迁移，截断尾行恢复与损坏行跳过均有测试。
2. **提示词拆分稳定前缀**：`speakerPrompts` 将成员身份、职责、群目标、备忘录、成员名册划为跨轮稳定的 `system`，把任务看板、轮次、最近对话和本轮要求留在 `user`；配合稳定 session id 提高 provider 前缀缓存命中，同时每轮组合重算量更小。
3. **回合内 transcript 本地视图**：编排器不再每个发言人从存储重新取整段消息，而用回合内列表增量维护，减少重复复制并保证本轮看到自己刚写入的回复。
4. **流式增量合并**：ViewModel 对 delta 做 60ms / 240 字符合并后发布，高频流式输出时大幅降低 Compose 状态更新与重组次数；成员消息到达时清空流式气泡消除重复渲染。

## 第四轮：提示词缓存前缀优化

继续压榨 provider 前缀缓存命中率与每轮 token 开销：

1. **对话窗口按块锚定**：原先 `transcriptTail` 每次从最新消息向旧滑动，追加一条新回复就可能让整段窗口起点前移，导致后续发言人的提示词前缀全部变化、缓存失效。现在先求最小可容纳起点，再向上取整到 `TRANSCRIPT_TRIM_BLOCK = 8` 条消息的块边界，窗口在整个 8 条消息区间内起点不变；追加的新回复只扩展尾部，连续发言/多轮可复用同一段前缀。
2. **易变内容后置**：`user` 提示词顺序调整为 `[任务看板]` → `[共同对话]` → `[本轮]`（轮次/剩余交接次数）→ `[回复要求]`。看板与按块锚定的历史在前，逐发言人变化的计数与要求在后，provider 能缓存到对话主体而非只缓存 system。
3. **确定性输出**：同一历史与状态重复构建提示词字节级一致（有测试锁定），避免无意义的缓存失效。

## UI / UX / UE 审核与修复

审核范围：群组列表、创建对话框、群聊房间、设置与任务看板、导航可发现性、触控与无障碍、状态反馈。

已修复：

1. **可发现性**：入口原先只在 设置 › Agent 群组；现在聊天右上角「…」菜单也加入「Agent 群组」（`MenuSymbols.Forum`，与菜单统一图标体系），聊天内可直接进入。
2. **离开防误触**：回合进行中点返回或系统返回手势会弹出「离开群组？」确认，说明会停止当前回合并照常记账，避免静默中断已产生用量的调用。
3. **状态反馈**：列表首屏有加载指示与空态「新建群组」按钮；群聊顶栏在运行中显示「X 发言中…」，输入栏占位提示「群成员正在回复…」。
4. **滚动体验**：新消息仅在读者位于底部附近时自动跟随，向上阅读历史不再被拉回；流式仍按 200 字符节流跟随。
5. **提及可用性**：输入框上方提供成员 `@` 快捷 Chip，一键插入路由可识别的精确名称；空房间提供「让主持人拆解 / 全员给结论」起步模板（只填入输入框，不自动消耗 token）。
6. **可复制性**：用户与成员消息文本使用 `SelectionContainer`，可长按选择复制。
7. **触控与一致性**：卡片删除、提示关闭、任务删除按钮提升到 40–44dp；列表卡片改用 `SectionDesign` 的圆角/边距/卡片色令牌，与设置页视觉节奏一致；任务看板常驻显示「点击任务切换状态」与 `n/50` 上限。
8. **设置保存反馈**：校验错误在对话框内就地显示，成功才关闭。

仍建议后续处理：

- 界面文案仍为中文硬编码，尚未接入 `values*/strings.xml` 多语言。
- 搜索与 Markdown 导出只有核心实现，界面未放入口；消息暂无单条重试/引用回复。
- 任务负责人（`ownerId`）尚无界面分配，只能由数据/未来工具写入。
- 成员 `@` Chip 在 6 个长名称时会横向滚动；未做语音输入与平板专门布局验证。
- 本轮改动未在真机/模拟器做目视验证（本机无 Android SDK），仅完成语法扫描与源码守卫核对。

## 验证

```
# 纯 Kotlin 核心（kotlinc 2.1.0 + JUnit 4.13.2 + org.json + coroutines-core 1.9.0）
AgentGroupEngineTest + AgentGroupOrchestratorTest + AgentGroupFileStoreTest: 40 tests, OK

# 仓库既有测试
node tools/bridge.test.mjs                                -> 6 pass / 0 fail
python3 tools/runtime.test.py                             -> 15 tests OK
python3 src/shared/usage/check_vectors.py ...             -> 44 / 44
```

覆盖：@ 解析、四种路由、交接上限、主持人收口、USD/token 预算窗口与止损、任务看板增删改、提示词拆分/稳定前缀/块锚定窗口与历史截断、导出/搜索、模板、规则校验与 token 估算、编解码兼容、追加式 NDJSON 日志/旧数组迁移/截断尾行恢复/水位压缩/缓存失效/损坏文件容错、编排流式事件/用量/预算/异常/超时/空回复/暂停/并发拒绝/取消。

**本机未执行**：Android SDK 缺失，未运行 Gradle 编译与 `:app:testDebugUnitTest`（含 `SettingsSplitTest`、Robolectric 测试与新界面编译）；需在 Android 构建环境执行一次完整构建与群聊实机验证。

## 已知限制 / 后续可选

- 群成员暂不调用工具；后续可把受限工具集（只读查询/任务更新）按群设置逐步开放。
- 群聊调用暂未写入全局 Token Usage 统计与备份包；仅保存在群组记录中。
- 群聊回合运行期间没有独立的常驻前台服务，退到后台时受系统进程策略影响。
- 导出 Markdown 已在核心与 ViewModel 提供，界面暂未放按钮；搜索同样仅有核心实现。
