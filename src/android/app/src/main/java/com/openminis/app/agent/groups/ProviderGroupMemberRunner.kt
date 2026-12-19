package com.openminis.app.agent.groups

import android.content.Context
import com.openminis.app.data.model.LLMMessage
import com.openminis.app.data.model.LLMStreamChunk
import com.openminis.app.data.model.LLMUsage
import com.openminis.app.data.model.ThinkingLevel
import com.openminis.app.data.repository.ProviderRepository
import com.openminis.app.logging.AppLogger
import com.openminis.app.provider.ProviderFactory
import java.util.UUID
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/**
 * Calls a real provider for one group member.
 *
 * A room pin, sub-agent pin or primary group restricts the call to that group.
 * Only fully unbound members may use the first usable text entry. A deterministic per-(group, member) session id keeps
 * provider-side session headers and prompt caching stable across rounds.
 *
 * Group members run text-only (no tools) in this first complete version: they
 * deliberate, review and answer; work with side effects remains in the main
 * conversation where its confirmations and tool gates live.
 */
class ProviderGroupMemberRunner(
    private val context: Context,
    private val repo: ProviderRepository,
) : GroupMemberRunner {
    override suspend fun run(
        groupId: String,
        speakerId: String,
        memberName: String,
        modelGroupId: String?,
        systemPrompt: String,
        prompt: String,
        onDelta: (String) -> Unit,
    ): GroupMemberReply {
        val def = repo.subAgent(speakerId)
            ?: error("子代理「$memberName」不存在或已被删除。")
        val agentPin = def.modelGroupId
        val entry = GroupTextRoute.resolve(repo, modelGroupId, agentPin)
            ?: error("成员「$memberName」没有可用的文本模型，请检查群内模型、子代理及默认组设置。未切换到其他模型组。")
        val instance = repo.instance(entry.providerInstanceId)?.takeIf { it.isEnabled }?.copy()
            ?: error("模型所属 Provider 已停用或不存在。")
        val apiKey = repo.requestCredential(instance)
            ?: error("Provider「${instance.label}」缺少可用凭证。")

        val sessionId = UUID.nameUUIDFromBytes("agent-group:$groupId:$speakerId".toByteArray()).toString()
        val provider = ProviderFactory.create(
            instance = instance,
            apiKey = apiKey,
            model = entry.model,
            context = context,
            sessionId = sessionId,
            overrides = entry.overrides,
        )

        // The orchestrator splits the prompt: [systemPrompt] is stable for this member
        // across rounds (cache-friendly prefix), while the transcript/task board arrive
        // as the user message. The sub-agent's own instructions ride on the stable half.
        val fullSystemPrompt = buildString {
            append(systemPrompt.trim())
            val instructions = def.instructions.trim()
            if (instructions.isNotEmpty()) {
                appendLine()
                appendLine()
                append("--- Sub agent instructions (set by the user) ---\n")
                append(instructions)
            }
        }

        val maxTokens = minOf(MAX_TOKENS, provider.effectiveMaxOutputTokens(entry.model))
            .coerceAtLeast(MIN_TOKENS)
        val text = StringBuilder()
        var usage: LLMUsage? = null
        // Credential renewal can suspend. Never deliver the prepared transcript to
        // a removed seat, a changed provider, or a different model after that wait.
        currentCoroutineContext().ensureActive()
        val latest = AgentGroupRepositoryProvider.get(context).group(groupId)
        val seat = latest?.members?.firstOrNull { it.agentId == speakerId }
        check(latest?.status == GroupStatus.ACTIVE && seat != null && seat.modelGroupId == modelGroupId) {
            "群成员或模型设置已变化，请重新发起。"
        }
        val current = repo.subAgent(speakerId)
        check(current != null && current.modelGroupId == agentPin &&
            GroupTextRoute.resolve(repo, modelGroupId, agentPin) == entry &&
            repo.instance(entry.providerInstanceId) == instance) {
            "子代理、模型或服务商配置已变化，本轮已停止。"
        }
        provider.streamMessage(
            messages = listOf(LLMMessage(role = LLMMessage.Role.USER, content = prompt)),
            systemPrompt = fullSystemPrompt,
            maxTokens = maxTokens,
            temperature = null,
            thinkingLevel = ThinkingLevel.OFF,
        ).collect { chunk ->
            when (chunk) {
                is LLMStreamChunk.Text -> {
                    if (chunk.text.isNotEmpty()) {
                        text.append(chunk.text)
                        onDelta(chunk.text)
                    }
                }
                is LLMStreamChunk.Usage -> usage = chunk.usage
                is LLMStreamChunk.Finished -> Unit
                else -> Unit
            }
        }
        val replyText = text.toString()
        val reportedTokens = usage?.let {
            it.inputTokens.coerceAtLeast(0).toLong() + it.outputTokens.coerceAtLeast(0).toLong()
        }?.coerceAtMost(Int.MAX_VALUE.toLong())?.toInt() ?: 0
        // Some relays close a stream without a usage frame; fall back to a conservative
        // estimate so token budgets and per-message counts cannot silently stay at zero.
        val totalTokens = reportedTokens.takeIf { it > 0 } ?: (
            AgentGroupRules.estimateTokens(fullSystemPrompt) +
                AgentGroupRules.estimateTokens(prompt) +
                AgentGroupRules.estimateTokens(replyText)
            ).coerceAtLeast(1)
        val label = entry.model.displayName.trim().ifEmpty { entry.model.id }
        AppLogger.info(TAG, "group=$groupId speaker=$speakerId model=$label tokens=$totalTokens")
        return GroupMemberReply(
            text = replyText,
            costUsd = 0.0,
            tokens = totalTokens,
            modelLabel = label,
        )
    }

    companion object {
        private const val TAG = "AgentGroupRunner"
        private const val MAX_TOKENS = 4096
        private const val MIN_TOKENS = 256
    }
}
