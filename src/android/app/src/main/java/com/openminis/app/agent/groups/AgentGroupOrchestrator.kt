package com.openminis.app.agent.groups

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withTimeout
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/** One member's reply to a group prompt. Usage fields are provider-reported when available. */
data class GroupMemberReply(
    val text: String,
    val costUsd: Double = 0.0,
    val tokens: Int = 0,
    val modelLabel: String = "",
)

/**
 * Host-supplied model call for one group member. Implementations resolve the
 * member's sub-agent definition, call the model, optionally stream deltas via
 * [onDelta], and return the final text plus usage.
 */
fun interface GroupMemberRunner {
    suspend fun run(
        groupId: String,
        speakerId: String,
        memberName: String,
        modelGroupId: String?,
        systemPrompt: String,
        prompt: String,
        onDelta: (String) -> Unit,
    ): GroupMemberReply
}

sealed interface GroupTurnEvent {
    data class MessageAdded(val message: GroupMessage) : GroupTurnEvent
    data class SpeakerStarted(val round: Int, val speakerId: String, val speakerName: String) : GroupTurnEvent
    data class SpeakerDelta(val speakerId: String, val delta: String) : GroupTurnEvent
}

data class GroupTurnResult(
    val group: AgentGroup,
    val messages: List<GroupMessage>,
    val stoppedReason: String? = null,
)

/**
 * Runs one multi-agent group round: persists the user message, asks the engine
 * who speaks next, calls [runner] for each speaker, charges usage, records the
 * reply and feeds mentions back into the queue until it empties, the budget
 * stops it, an error occurs or the turn is cancelled.
 *
 * Pure Kotlin + coroutines: no Android types, so orchestration is covered by
 * plain unit tests with a fake runner and an in-memory store.
 */
class AgentGroupOrchestrator(
    private val store: AgentGroupStore,
    private val runner: GroupMemberRunner,
    private val callTimeoutMs: Long = DEFAULT_CALL_TIMEOUT_MS,
    private val now: () -> Long = { System.currentTimeMillis() },
    private val dayKey: () -> String = { SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date(now())) },
    private val monthKey: () -> String = { SimpleDateFormat("yyyy-MM", Locale.US).format(Date(now())) },
) {
    init {
        require(callTimeoutMs > 0) { "callTimeoutMs must be positive" }
    }

    /** Groups with a turn currently in flight, so a double send cannot interleave two speakers. */
    private val active = ConcurrentHashMap.newKeySet<String>()

    /**
     * Sends [userText] to [groupId] and runs the resulting speaker queue to completion.
     *
     * Returns null only when [groupId] does not exist. When another turn for the same
     * group is still running, returns the current snapshot with a stopped reason and
     * writes nothing.
     */
    suspend fun sendUserMessage(
        groupId: String,
        userText: String,
        roster: Map<String, String>,
        onEvent: (GroupTurnEvent) -> Unit = {},
    ): GroupTurnResult? {
        if (!active.add(groupId)) {
            val current = store.group(groupId) ?: return null
            return GroupTurnResult(current, store.messages(groupId), "群组正在回复中，请等待当前回合结束。")
        }
        try {
            return runTurn(groupId, userText, roster, onEvent)
        } finally {
            active.remove(groupId)
        }
    }

    fun isRunning(groupId: String): Boolean = groupId in active

    private suspend fun runTurn(
        groupId: String,
        userText: String,
        roster: Map<String, String>,
        onEvent: (GroupTurnEvent) -> Unit,
    ): GroupTurnResult? {
        var group = store.group(groupId) ?: return null
        val initial = group
        val text = userText.trim()
        require(text.isNotEmpty()) { "消息不能为空。" }
        val day = dayKey()
        val month = monthKey()

        val existing = store.messages(groupId)
        val round = ((existing.maxOfOrNull { it.round } ?: 0) + 1).coerceAtLeast(1)

        val userMessage = GroupMessage(
            round = round,
            role = GroupMessage.ROLE_USER,
            text = text.take(AgentGroupLimits.MESSAGE_MAX),
            createdAt = now(),
        )
        store.appendMessage(groupId, userMessage)
        onEvent(GroupTurnEvent.MessageAdded(userMessage))
        // Local append-only view of the conversation for this turn, so building each
        // speaker prompt does not copy the whole transcript from the store again.
        val transcript = ArrayList<GroupMessage>(existing.size + 8)
        transcript.addAll(existing)
        transcript.add(userMessage)

        var state = AgentGroupEngine.startTurn(group, roster, userMessage.text, day, month, round)
        if (state.stoppedReason != null) {
            val reason = state.stoppedReason!!
            appendNotice(groupId, round, reason, onEvent)
            return GroupTurnResult(group, store.messages(groupId), reason)
        }

        var stopReason: String? = null
        var calls = 0
        while (true) {
            val speakerId = AgentGroupEngine.nextSpeaker(state) ?: break
            if (calls >= MAX_CALLS_PER_TURN) {
                stopReason = "本轮发言次数达到上限（$MAX_CALLS_PER_TURN 次），已停止。"
                break
            }
            if (!currentCoroutineContext().isActive) {
                stopReason = "本轮已停止。"
                break
            }
            group = store.group(groupId) ?: return null
            if (group.status != GroupStatus.ACTIVE || group.members != initial.members ||
                group.routing != initial.routing || group.leadId != initial.leadId) {
                stopReason = "群组状态、成员或路由已变更，请重新发起本轮。"
                break
            }
            val budgetReason = AgentGroupEngine.budgetStopReason(group, day, month)
            if (budgetReason != null) {
                stopReason = budgetReason
                break
            }
            val speakerName = roster[speakerId]?.trim()?.takeIf { it.isNotEmpty() } ?: speakerId
            val member = group.members.firstOrNull { it.agentId == speakerId }
            if (member == null || roster[speakerId].isNullOrBlank()) {
                stopReason = "待发言成员已不在群中，已停止本轮。"
                break
            }
            val prompts = AgentGroupEngine.speakerPrompts(
                group = group,
                roster = roster,
                speakerId = speakerId,
                state = state,
                transcript = transcript,
            )
            onEvent(GroupTurnEvent.SpeakerStarted(state.round, speakerId, speakerName))

            // A listener can change membership at SpeakerStarted, before dispatch.
            val current = store.group(groupId) ?: return null
            if (current.status != GroupStatus.ACTIVE || current.members != group.members ||
                current.routing != group.routing || current.leadId != group.leadId ||
                AgentGroupEngine.budgetStopReason(current, day, month) != null) {
                stopReason = "发送前群组配置或预算变化，请重新发起本轮。"
                break
            }
            val reply = try {
                withTimeout(callTimeoutMs) {
                    runner.run(
                        groupId,
                        speakerId,
                        speakerName,
                        member.modelGroupId,
                        prompts.system,
                        prompts.user,
                    ) { delta ->
                        if (delta.isNotEmpty()) {
                            onEvent(GroupTurnEvent.SpeakerDelta(speakerId, delta))
                        }
                    }
                }
            } catch (e: TimeoutCancellationException) {
                stopReason = "成员「$speakerName」回复超时（${callTimeoutMs / 1000} 秒）。"
                break
            } catch (e: CancellationException) {
                if (e.cause == null || !currentCoroutineContext().isActive) {
                    appendNotice(groupId, state.round, "本轮已中断。", onEvent)
                    throw e
                }
                // Some providers report a mid-stream failure by cancelling the collector.
                stopReason = "成员「$speakerName」调用失败：${reasonOf(e.cause ?: e)}"
                break
            } catch (e: Throwable) {
                stopReason = "成员「$speakerName」调用失败：${reasonOf(e)}"
                break
            }

            calls++
            val cost = reply.costUsd.takeIf { it.isFinite() && it > 0.0 } ?: 0.0
            val tokens = reply.tokens.coerceAtLeast(0)
            group = store.updateExisting(groupId) { latest ->
                AgentGroupEngine.chargeUsage(latest, cost, tokens, day, month)
            } ?: return null

            val replyText = reply.text.trim().take(AgentGroupLimits.MESSAGE_MAX)
            if (replyText.isEmpty()) {
                stopReason = "成员「$speakerName」没有返回内容。"
                break
            }
            val mentions = AgentGroupEngine.parseMentions(
                replyText,
                AgentGroupEngine.enabledMembers(group, roster),
                roster,
            ).memberIds
            val message = GroupMessage(
                round = state.round,
                role = GroupMessage.ROLE_AGENT,
                speakerId = speakerId,
                speakerName = speakerName,
                text = replyText,
                mentions = mentions,
                costUsd = cost,
                tokens = tokens,
                modelLabel = reply.modelLabel.trim().take(MODEL_LABEL_MAX),
                createdAt = now(),
            )
            store.appendMessage(groupId, message)
            transcript.add(message)
            onEvent(GroupTurnEvent.MessageAdded(message))

            state = AgentGroupEngine.afterReply(group, roster, state, speakerId, replyText, day, month)
            if (state.stoppedReason != null) {
                stopReason = state.stoppedReason
                break
            }
        }

        if (stopReason != null) appendNotice(groupId, state.round, "本轮已停止：$stopReason", onEvent)
        val latest = store.group(groupId) ?: group
        return GroupTurnResult(latest, store.messages(groupId), stopReason)
    }

    private fun appendNotice(
        groupId: String,
        round: Int,
        text: String,
        onEvent: (GroupTurnEvent) -> Unit,
    ) {
        val message = GroupMessage(
            round = round,
            role = GroupMessage.ROLE_SYSTEM,
            text = text.take(AgentGroupLimits.MESSAGE_MAX),
            createdAt = now(),
        )
        store.appendMessage(groupId, message)
        onEvent(GroupTurnEvent.MessageAdded(message))
    }

    private fun reasonOf(error: Throwable): String {
        val detail = error.message?.trim()?.take(200)
        return detail?.takeIf { it.isNotEmpty() } ?: error.javaClass.simpleName
    }

    companion object {
        const val DEFAULT_CALL_TIMEOUT_MS = 180_000L
        const val MODEL_LABEL_MAX = 80

        /** 6 members + 6 hand-offs + lead closing can never legitimately exceed this. */
        const val MAX_CALLS_PER_TURN = 24
    }
}
