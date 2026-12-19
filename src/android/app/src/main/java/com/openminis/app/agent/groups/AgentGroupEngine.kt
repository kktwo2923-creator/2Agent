package com.openminis.app.agent.groups

/**
 * Pure orchestration rules for an Agent Group — the Android counterpart of a DSH
 * group room (dsh-grok-bot): @ routing, round-robin, panel and moderated rounds,
 * bounded hand-offs, shared goal/memo/task board, and a budget gate that runs
 * before the next model call.
 *
 * Nothing here talks to a model, disk or Compose: the host supplies the roster
 * (sub-agent id → name) and budget day/month keys, calls the returned speakers
 * in order, then feeds every reply back through [afterReply].
 */
object AgentGroupEngine {

    /** Messages dropped per window advance; keeps the transcript prefix stable for prefix caching. */
    internal const val TRANSCRIPT_TRIM_BLOCK = 8

    data class MentionMatch(
        val memberIds: List<String>,
        val unknown: List<String>,
        val everyone: Boolean,
    )

    /** Members whose sub-agent still exists in [roster], in seat order. */
    fun enabledMembers(group: AgentGroup, roster: Map<String, String>): List<GroupMember> =
        group.members.filter { m -> roster[m.agentId]?.isNotBlank() == true }

    private fun displayName(memberId: String, roster: Map<String, String>): String =
        roster[memberId]?.trim().orEmpty().ifEmpty { memberId }

    fun leadId(group: AgentGroup, roster: Map<String, String>): String? {
        val enabled = enabledMembers(group, roster)
        return group.leadId?.takeIf { id -> enabled.any { it.agentId == id } }
            ?: enabled.firstOrNull()?.agentId
    }

    private fun isAsciiWord(c: Char): Boolean =
        c in 'a'..'z' || c in 'A'..'Z' || c in '0'..'9' || c == '_'

    private fun matchKeyword(text: String, start: Int, keyword: String): Int? {
        if (!text.regionMatches(start, keyword, 0, keyword.length, ignoreCase = true)) return null
        val end = start + keyword.length
        return end.takeIf { it == text.length || !isAsciiWord(text[it]) }
    }

    /**
     * Finds `@member` tokens against the live roster. Longest names win, matching
     * is case-insensitive, and a name ending before ASCII punctuation or CJK text
     * still counts ("@Reviewer，请看"). A leading ASCII word before '@' (an email
     * like `dev@Reviewer`) is not treated as a mention. `@everyone` / `@all`
     * expands to every enabled member in seat order.
     */
    fun parseMentions(
        text: String,
        members: List<GroupMember>,
        roster: Map<String, String>,
    ): MentionMatch {
        val named = members.mapNotNull { member ->
            val name = roster[member.agentId]?.trim().orEmpty()
            if (name.isEmpty()) null else Triple(member.agentId, name, member.agentId)
        }.sortedWith(compareByDescending<Triple<String, String, String>> { it.second.length }.thenBy { it.second })

        val ids = LinkedHashSet<String>()
        val unknown = LinkedHashSet<String>()
        var everyone = false
        var i = 0
        while (i < text.length) {
            if (text[i] == '@' && (i == 0 || !isAsciiWord(text[i - 1]))) {
                val start = i + 1
                val every = matchKeyword(text, start, "everyone") ?: matchKeyword(text, start, "all")
                if (every != null) {
                    everyone = true
                    i = every
                    continue
                }
                var matched = false
                for ((id, name, _) in named) {
                    if (text.regionMatches(start, name, 0, name.length, ignoreCase = true)) {
                        val end = start + name.length
                        if (end == text.length || !isAsciiWord(text[end])) {
                            ids.add(id)
                            i = end
                            matched = true
                            break
                        }
                    }
                }
                if (matched) continue
                var end = start
                while (end < text.length && !text[end].isWhitespace() &&
                    text[end] !in ",.;:!?，。；：！？()（）[]【】") end++
                if (end > start) {
                    unknown.add(text.substring(start, end))
                    i = end
                    continue
                }
            }
            i++
        }
        val resolved = if (everyone) members.map { it.agentId } else ids.toList()
        return MentionMatch(resolved, unknown.toList(), everyone)
    }

    /** Reasons a new model call must not start. Null means the budget allows it. */
    fun budgetStopReason(group: AgentGroup, dayKey: String, monthKey: String): String? {
        val budget = group.budget.sanitized()
        val today = if (dayKey == group.dayKey) group.spentTodayUsd else 0.0
        val month = if (monthKey == group.monthKey) group.spentMonthUsd else 0.0
        val todayTokens = if (dayKey == group.dayKey) group.spentTodayTokens else 0L
        val monthTokens = if (monthKey == group.monthKey) group.spentMonthTokens else 0L
        if (budget.totalUsd != null && group.spentTotalUsd >= budget.totalUsd) {
            return "已达群组总预算上限（$${budget.totalUsd}）。"
        }
        if (budget.dailyUsd != null && today >= budget.dailyUsd) {
            return "已达群组每日预算上限（$${budget.dailyUsd}）。"
        }
        if (budget.monthlyUsd != null && month >= budget.monthlyUsd) {
            return "已达群组每月预算上限（$${budget.monthlyUsd}）。"
        }
        if (budget.totalTokens != null && group.spentTotalTokens >= budget.totalTokens) {
            return "已达群组总 token 预算上限（${budget.totalTokens} tokens）。"
        }
        if (budget.dailyTokens != null && todayTokens >= budget.dailyTokens) {
            return "已达群组每日 token 预算上限（${budget.dailyTokens} tokens）。"
        }
        if (budget.monthlyTokens != null && monthTokens >= budget.monthlyTokens) {
            return "已达群组每月 token 预算上限（${budget.monthlyTokens} tokens）。"
        }
        return null
    }

    /** Adds one speaker's USD usage; a new [dayKey]/[monthKey] resets that window first. */
    fun charge(group: AgentGroup, costUsd: Double, dayKey: String, monthKey: String): AgentGroup =
        chargeUsage(group, costUsd, tokens = 0, dayKey = dayKey, monthKey = monthKey)

    /**
     * Adds one speaker's usage. Both USD and provider-reported token counts are recorded;
     * negative, NaN or infinite values are ignored so a malformed response cannot refund quota.
     */
    fun chargeUsage(
        group: AgentGroup,
        costUsd: Double,
        tokens: Int,
        dayKey: String,
        monthKey: String,
    ): AgentGroup {
        val cost = costUsd.takeIf { it.isFinite() && it > 0.0 } ?: 0.0
        val used = tokens.coerceAtLeast(0).toLong()
        val today = if (dayKey == group.dayKey) group.spentTodayUsd else 0.0
        val month = if (monthKey == group.monthKey) group.spentMonthUsd else 0.0
        val todayTokens = if (dayKey == group.dayKey) group.spentTodayTokens else 0L
        val monthTokens = if (monthKey == group.monthKey) group.spentMonthTokens else 0L
        return group.copy(
            spentTotalUsd = group.spentTotalUsd + cost,
            spentTodayUsd = today + cost,
            spentMonthUsd = month + cost,
            spentTotalTokens = group.spentTotalTokens + used,
            spentTodayTokens = todayTokens + used,
            spentMonthTokens = monthTokens + used,
            dayKey = dayKey,
            monthKey = monthKey,
            updatedAt = System.currentTimeMillis(),
        )
    }

    /**
     * Builds the initial speaker queue for a user message.
     *
     * - MENTION: mentioned members first, else the lead, else the first seat.
     * - ROUND_ROBIN / PANEL: every enabled member in seat order.
     * - MODERATED: the lead opens, may pull specialists in, then closes.
     */
    fun startTurn(
        group: AgentGroup,
        roster: Map<String, String>,
        userText: String,
        dayKey: String,
        monthKey: String,
        round: Int = 1,
    ): GroupTurnState {
        if (group.status != GroupStatus.ACTIVE) {
            return GroupTurnState(round = round, stoppedReason = "群组当前为${group.status.label}，不能开始新一轮。")
        }
        val enabled = enabledMembers(group, roster)
        if (enabled.isEmpty()) {
            return GroupTurnState(round = round, stoppedReason = "群组没有可用成员。")
        }
        budgetStopReason(group, dayKey, monthKey)?.let {
            return GroupTurnState(round = round, stoppedReason = it)
        }
        val pending = when (group.routing) {
            GroupRoutingMode.MENTION -> {
                val match = parseMentions(userText, enabled, roster)
                if (match.everyone || match.memberIds.isNotEmpty()) {
                    match.memberIds.distinct()
                } else {
                    listOfNotNull(leadId(group, roster) ?: enabled.first().agentId)
                }
            }
            GroupRoutingMode.ROUND_ROBIN, GroupRoutingMode.PANEL -> enabled.map { it.agentId }
            GroupRoutingMode.MODERATED -> listOfNotNull(leadId(group, roster) ?: enabled.first().agentId)
        }
        return GroupTurnState(round = round, pending = pending)
    }

    fun nextSpeaker(state: GroupTurnState): String? =
        if (state.stoppedReason != null) null else state.pending.firstOrNull()

    fun remainingHandoffs(group: AgentGroup, state: GroupTurnState): Int =
        (group.handoffLimit.coerceIn(0, AgentGroupLimits.MAX_HANDOFFS) - state.handoffs).coerceAtLeast(0)

    /**
     * Consumes the reply of the speaker at the front of [GroupTurnState.pending]
     * and returns the queue for the next call. Callers should [charge] the group
     * first (or call this after recording usage) so the budget gate sees it.
     */
    fun afterReply(
        group: AgentGroup,
        roster: Map<String, String>,
        state: GroupTurnState,
        speakerId: String,
        replyText: String,
        dayKey: String,
        monthKey: String,
    ): GroupTurnState {
        if (state.stoppedReason != null) return state
        if (state.pending.firstOrNull() != speakerId) {
            return state.copy(pending = emptyList(), stoppedReason = "发言顺序不一致，已停止本轮。")
        }
        val spoken = state.spoken + speakerId
        val rest = state.pending.drop(1)
        budgetStopReason(group, dayKey, monthKey)?.let {
            return state.copy(pending = emptyList(), spoken = spoken, stoppedReason = it)
        }
        val enabled = enabledMembers(group, roster)
        val enabledIds = enabled.map { it.agentId }.toSet()
        return when (group.routing) {
            GroupRoutingMode.MENTION -> {
                val pending = rest.toMutableList()
                var handoffs = state.handoffs
                val match = parseMentions(replyText, enabled, roster)
                val candidates = if (match.everyone) enabled.map { it.agentId } else match.memberIds
                val limit = group.handoffLimit.coerceIn(0, AgentGroupLimits.MAX_HANDOFFS)
                for (id in candidates) {
                    if (id !in enabledIds || id == speakerId || id in spoken || id in pending) continue
                    if (handoffs >= limit) break
                    pending.add(id)
                    handoffs++
                }
                state.copy(pending = pending, spoken = spoken, handoffs = handoffs)
            }
            GroupRoutingMode.ROUND_ROBIN, GroupRoutingMode.PANEL -> {
                // Mentions are advisory in these modes; the queue stays in seat order.
                state.copy(pending = rest, spoken = spoken)
            }
            GroupRoutingMode.MODERATED -> moderatedAfterReply(
                group, roster, state, speakerId, replyText, enabled, enabledIds, spoken, rest,
            )
        }
    }

    private fun moderatedAfterReply(
        group: AgentGroup,
        roster: Map<String, String>,
        state: GroupTurnState,
        speakerId: String,
        replyText: String,
        enabled: List<GroupMember>,
        enabledIds: Set<String>,
        spoken: Set<String>,
        rest: List<String>,
    ): GroupTurnState {
        val lead = leadId(group, roster) ?: return state.copy(
            pending = emptyList(), spoken = spoken, leadClosing = false, stoppedReason = "主持人不在此群组中。",
        )
        // The lead's second turn is the closing synthesis; it never queues more hand-offs.
        if (speakerId == lead && state.leadClosing) {
            return state.copy(pending = rest, spoken = spoken, leadClosing = false)
        }
        val pending = rest.toMutableList()
        var handoffs = state.handoffs
        val limit = group.handoffLimit.coerceIn(0, AgentGroupLimits.MAX_HANDOFFS)
        val match = parseMentions(replyText, enabled, roster)
        val candidates = (if (match.everyone) enabled.map { it.agentId } else match.memberIds)
            .filter { it != lead }
        for (id in candidates) {
            if (id !in enabledIds || id == speakerId || id in spoken || id in pending) continue
            if (handoffs >= limit) break
            pending.add(id)
            handoffs++
        }
        return if (speakerId == lead) {
            // Opening turn: if specialists were queued, the lead owes a closing reply afterwards.
            state.copy(
                pending = pending,
                spoken = spoken,
                handoffs = handoffs,
                leadClosing = pending.isNotEmpty(),
            )
        } else {
            // After a specialist finishes with an empty queue, bring the lead back to close.
            if (pending.isEmpty() && state.leadClosing) pending.add(lead)
            state.copy(pending = pending, spoken = spoken, handoffs = handoffs, leadClosing = state.leadClosing)
        }
    }

    /** Replaces a task by id or appends a new one. Titles are trimmed and bounded. */
    fun putTask(group: AgentGroup, task: GroupTask): AgentGroup {
        val title = task.title.trim()
        require(title.isNotEmpty()) { "任务标题不能为空。" }
        require(title.length <= AgentGroupLimits.TASK_TITLE_MAX) {
            "任务标题最多 ${AgentGroupLimits.TASK_TITLE_MAX} 字。"
        }
        val now = System.currentTimeMillis()
        val normalized = task.copy(title = title, updatedAt = now)
        val existing = group.tasks.indexOfFirst { it.id == normalized.id }
        val tasks = if (existing >= 0) {
            group.tasks.toMutableList().also { it[existing] = normalized }
        } else {
            require(group.tasks.size < AgentGroupLimits.MAX_TASKS) {
                "一个群组最多保留 ${AgentGroupLimits.MAX_TASKS} 个任务。"
            }
            group.tasks + normalized
        }
        return group.copy(tasks = tasks, updatedAt = now)
    }

    fun moveTask(group: AgentGroup, taskId: String, status: GroupTaskStatus): AgentGroup {
        require(group.tasks.any { it.id == taskId }) { "任务不存在。" }
        return group.copy(
            tasks = group.tasks.map { if (it.id == taskId) it.copy(status = status, updatedAt = System.currentTimeMillis()) else it },
            updatedAt = System.currentTimeMillis(),
        )
    }

    fun assignTask(group: AgentGroup, taskId: String, ownerId: String?): AgentGroup {
        require(group.tasks.any { it.id == taskId }) { "任务不存在。" }
        return group.copy(
            tasks = group.tasks.map { if (it.id == taskId) it.copy(ownerId = ownerId, updatedAt = System.currentTimeMillis()) else it },
            updatedAt = System.currentTimeMillis(),
        )
    }

    fun removeTask(group: AgentGroup, taskId: String): AgentGroup {
        require(group.tasks.any { it.id == taskId }) { "任务不存在。" }
        return group.copy(
            tasks = group.tasks.filterNot { it.id == taskId },
            updatedAt = System.currentTimeMillis(),
        )
    }

    private fun taskBoard(group: AgentGroup, roster: Map<String, String>): String {
        if (group.tasks.isEmpty()) return "（暂无任务）"
        return group.tasks.joinToString("\n") { task ->
            val mark = when (task.status) {
                GroupTaskStatus.TODO -> "[ ]"
                GroupTaskStatus.DOING -> "[~]"
                GroupTaskStatus.DONE -> "[x]"
            }
            val owner = task.ownerId?.takeIf { it in roster }?.let { " @${displayName(it, roster)}" }.orEmpty()
            "$mark ${task.title}$owner"
        }
    }

    private fun transcriptLine(message: GroupMessage, roster: Map<String, String>): String {
        val name = message.speakerName.ifBlank {
            message.speakerId?.let { displayName(it, roster) } ?: if (message.role == GroupMessage.ROLE_USER) "用户" else "助手"
        }
        return "$name: ${message.text.trim()}\n"
    }

    /**
     * Renders the recent transcript within [maxChars].
     *
     * The window is dropped in fixed blocks of [TRANSCRIPT_TRIM_BLOCK] messages
     * (rounded up from the minimal fitting start) instead of sliding by one
     * message on every append, so consecutive speakers get an identical prefix
     * and the provider can reuse its prompt cache.
     *
     * Only the tail window is formatted: a 2,000-message transcript would
     * otherwise trim and concatenate every message for every speaker turn. A
     * cheap role count fixes the block boundary, then messages are walked
     * backwards only until the character budget is filled.
     */
    private fun transcriptTail(
        messages: List<GroupMessage>,
        roster: Map<String, String>,
        maxChars: Int,
    ): String {
        var totalLines = 0
        for (message in messages) {
            if (message.role != GroupMessage.ROLE_SYSTEM) totalLines++
        }
        if (totalLines == 0) return "（暂无历史）"

        // Reversed window: slot 0 is the newest line. Each visited message is
        // formatted once; messages older than the budget stay untouched.
        val window = ArrayList<String>(16)
        var used = 0
        var seq = totalLines - 1
        var msgIndex = messages.size - 1
        while (msgIndex >= 0 && seq >= 0) {
            val message = messages[msgIndex--]
            if (message.role == GroupMessage.ROLE_SYSTEM) continue
            val line = transcriptLine(message, roster)
            if (used > 0 && used + line.length > maxChars) break
            used += line.length
            window.add(line)
            seq--
        }
        val idealStart = seq + 1
        val start = if (idealStart == 0) 0 else {
            val block = ((idealStart + TRANSCRIPT_TRIM_BLOCK - 1) / TRANSCRIPT_TRIM_BLOCK) * TRANSCRIPT_TRIM_BLOCK
            if (block < totalLines) block else idealStart
        }
        val out = StringBuilder()
        val includeCount = (totalLines - start).coerceAtMost(window.size)
        for (i in includeCount - 1 downTo 0) {
            val line = window[i]
            if (out.isNotEmpty() && out.length + line.length > maxChars) break
            if (out.isEmpty() && line.length > maxChars) out.append(line.take(maxChars)) else out.append(line)
        }
        return out.toString().trim().ifEmpty { "（暂无历史）" }
    }

    /**
     * Split prompt for one speaker:
     *
     * - [SpeakerPrompts.system] holds everything stable for that member across turns
     *   (identity, role, group goal/memo, member roster). Providers cache a stable
     *   prefix, so keeping edits out of this half lets repeated rounds hit the cache.
     * - [SpeakerPrompts.user] holds the changing parts (task board, round counters,
     *   recent transcript tail, per-round reply instructions) as conversation data.
     */
    data class SpeakerPrompts(val system: String, val user: String)

    fun speakerPrompts(
        group: AgentGroup,
        roster: Map<String, String>,
        speakerId: String,
        state: GroupTurnState,
        transcript: List<GroupMessage>,
        maxTranscriptChars: Int = AgentGroupLimits.PROMPT_TRANSCRIPT_CHARS,
    ): SpeakerPrompts {
        val member = group.members.firstOrNull { it.agentId == speakerId }
        val selfName = displayName(speakerId, roster)
        val role = member?.role?.trim().orEmpty()
        val others = enabledMembers(group, roster).filter { it.agentId != speakerId }
            .joinToString("、") { "${displayName(it.agentId, roster)}（${it.role.ifBlank { "成员" }}）" }
            .ifEmpty { "（无）" }
        val remaining = remainingHandoffs(group, state)
        val tail = transcriptTail(transcript, roster, maxTranscriptChars.coerceAtLeast(200))

        val system = buildString {
            appendLine("你是 Agent 群组「${group.name}」中的成员「$selfName」" + (if (role.isNotEmpty()) "，职责：$role。" else "。"))
            appendLine("你只以「$selfName」的身份发言，不代替其他成员或用户；不确定的事实要标明不确定。")
            appendLine("可 @ 的其他成员：$others")
            appendLine()
            appendLine("[群目标]")
            appendLine(group.goal.trim().ifEmpty { "（未设置）" })
            if (group.memo.isNotBlank()) {
                appendLine()
                appendLine("[群备忘录 · 用户维护的长期设定，优先于普通对话]")
                appendLine(group.memo.trim())
            }
        }.trim()

        val user = buildString {
            // Order matters for provider prefix caching: the task board and the
            // shared conversation change slowly (and the transcript window is block-
            // anchored), so they come first; round counters / remaining hand-offs /
            // reply instructions change on every speaker and come last.
            appendLine("[任务看板]")
            appendLine(taskBoard(group, roster))
            appendLine()
            appendLine("[共同对话（最近内容）]")
            appendLine(tail)
            appendLine()
            appendLine("[本轮]")
            appendLine("第 ${state.round} 轮 · 路由模式：${group.routing.label} · 剩余 @ 交接次数：$remaining")
            appendLine()
            appendLine("[回复要求]")
            appendLine("- 使用用户的语言，简洁、具体，直接推进目标；不要复述整段历史。")
            when (group.routing) {
                GroupRoutingMode.MENTION ->
                    if (remaining > 0) appendLine("- 需要其他成员接手或补充时，在回复中写 @成员名；每次交接都会消耗次数。")
                    else appendLine("- 本轮交接次数已用完，请直接给出你这一棒的结果。")
                GroupRoutingMode.MODERATED ->
                    if (speakerId == leadId(group, roster)) {
                        if (state.leadClosing) appendLine("- 这是主持人收口：综合已有结果，给出结论、未解决项和下一步；不要再派活。")
                        else appendLine("- 你是主持人：先简要拆解，再按需 @成员 分配；全部完成后你会再收口。")
                    } else appendLine("- 你被主持人邀请发言：只回答被问到的部分，完成即停，等待主持人收口。")
                GroupRoutingMode.ROUND_ROBIN ->
                    appendLine("- 依次发言模式：基于前一位的发言补充或纠偏，不要重复已完成内容。")
                GroupRoutingMode.PANEL ->
                    appendLine("- 圆桌模式：独立给出你的判断和依据，不需要等待或呼叫其他成员。")
            }
            appendLine("- 需要更新任务时，在正文里明确说明任务状态变化；不要声称执行过你并未执行的操作。")
        }.trim()

        return SpeakerPrompts(system = system, user = user)
    }

    /**
     * Combined prompt for one speaker (stable system half + dynamic user half).
     * Kept as the single-string entry point for tests and callers that do not split.
     */
    fun speakerPrompt(
        group: AgentGroup,
        roster: Map<String, String>,
        speakerId: String,
        state: GroupTurnState,
        transcript: List<GroupMessage>,
        maxTranscriptChars: Int = AgentGroupLimits.PROMPT_TRANSCRIPT_CHARS,
    ): String {
        val prompts = speakerPrompts(group, roster, speakerId, state, transcript, maxTranscriptChars)
        return prompts.system + "\n\n" + prompts.user
    }

    /** Markdown export of the room: header, goal/memo, board, then the transcript. */
    fun exportMarkdown(
        group: AgentGroup,
        roster: Map<String, String>,
        messages: List<GroupMessage>,
    ): String = buildString {
        appendLine("# ${group.name}")
        appendLine()
        appendLine("- 路由模式：${group.routing.label}")
        appendLine("- 主持人：${leadId(group, roster)?.let { displayName(it, roster) } ?: "（无）"}")
        appendLine("- 成员：${group.members.joinToString("、") { m ->
            val role = m.role.trim()
            displayName(m.agentId, roster) + if (role.isNotEmpty()) "（$role）" else ""
        }}")
        if (group.goal.isNotBlank()) {
            appendLine()
            appendLine("## 目标")
            appendLine()
            appendLine(group.goal.trim())
        }
        if (group.memo.isNotBlank()) {
            appendLine()
            appendLine("## 群备忘录")
            appendLine()
            appendLine(group.memo.trim())
        }
        if (group.tasks.isNotEmpty()) {
            appendLine()
            appendLine("## 任务看板")
            appendLine()
            for (task in group.tasks) {
                val box = if (task.status == GroupTaskStatus.DONE) "x" else " "
                val owner = task.ownerId?.takeIf { it in roster }?.let { "（@${displayName(it, roster)}）" }.orEmpty()
                appendLine("- [$box] ${task.title}$owner — ${task.status.label}")
            }
        }
        appendLine()
        appendLine("## 对话")
        for (message in messages) {
            if (message.role == GroupMessage.ROLE_SYSTEM) continue
            val name = message.speakerName.ifBlank {
                message.speakerId?.let { displayName(it, roster) } ?: if (message.role == GroupMessage.ROLE_USER) "用户" else "成员"
            }
            val cost = if (message.costUsd > 0.0) " · $${"%.4f".format(java.util.Locale.US, message.costUsd)}" else ""
            val tokens = if (message.tokens > 0) " · ${message.tokens} tokens" else ""
            appendLine()
            appendLine("### $name$cost$tokens")
            appendLine()
            appendLine(message.text.trim())
        }
    }

    fun searchMessages(messages: List<GroupMessage>, query: String): List<GroupMessage> {
        val q = query.trim()
        if (q.isEmpty()) return emptyList()
        return messages.filter { it.role != GroupMessage.ROLE_SYSTEM && it.text.contains(q, ignoreCase = true) }
    }
}
