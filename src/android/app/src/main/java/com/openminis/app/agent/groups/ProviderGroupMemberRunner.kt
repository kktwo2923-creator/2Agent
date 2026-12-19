package com.openminis.app.agent.groups

import android.content.Context
import com.openminis.app.agent.jobs.ModelTierResolver
import com.openminis.app.agent.jobs.SubAgentModelChoice
import com.openminis.app.data.model.LLMMessage
import com.openminis.app.data.model.LLMStreamChunk
import com.openminis.app.data.model.LLMUsage
import com.openminis.app.data.model.ModelEntry
import com.openminis.app.data.model.ThinkingLevel
import com.openminis.app.data.repository.ProviderRepository
import com.openminis.app.logging.AppLogger
import com.openminis.app.provider.ProviderFactory
import java.util.UUID

/**
 * Calls a real provider for one group member.
 *
 * The sub-agent definition supplies the model (pinned group or the user's default
 * primary group, falling back to the first usable model entry) and the member's
 * user-written instructions. A deterministic per-(group, member) session id keeps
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
        // A per-group member override outranks the sub agent's own pinned group.
        val entry = resolveEntry(modelGroupId ?: def.modelGroupId)
            ?: error("没有可用模型：请先在设置中配置 Provider 与模型。")
        val instance = repo.instance(entry.providerInstanceId)
            ?: error("模型所属 Provider 实例已不存在。")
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

    private fun resolveEntry(pinnedGroupId: String?): ModelEntry? {
        val entries = repo.config.value.modelEntries
        val resolution = runCatching {
            ModelTierResolver.resolveForSubAgent(
                pinnedGroupId = pinnedGroupId,
                choice = SubAgentModelChoice.DEFAULT_MODEL,
                repo = repo,
                parentBindingJson = null,
                parentModelId = null,
                parentActiveEntryId = null,
            )
        }.getOrNull()
        if (resolution != null) {
            resolution.resolvedEntryId?.let { id -> entries.firstOrNull { it.id == id } }?.let { return it }
            entries.firstOrNull { it.model.id == resolution.seedModelId }?.let { return it }
        }
        return repo.allVisibleEntries().firstOrNull { entry ->
            val instance = repo.instance(entry.providerInstanceId)
            instance != null && instance.isEnabled && repo.hasAnyCredential(instance)
        }
    }

    companion object {
        private const val TAG = "AgentGroupRunner"
        private const val MAX_TOKENS = 4096
        private const val MIN_TOKENS = 256
    }
}
