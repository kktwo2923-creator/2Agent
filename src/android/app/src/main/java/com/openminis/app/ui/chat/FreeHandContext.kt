package com.openminis.app.ui.chat

import com.openminis.app.data.ContextOffload
import com.openminis.app.data.ContextSizeMeter
import com.openminis.app.data.model.AgentContentPart
import com.openminis.app.data.model.AgentToolDefinition
import com.openminis.app.data.model.AgentToolParam
import com.openminis.app.data.model.LLMMessage
import com.openminis.app.provider.ToolPairing
import com.openminis.app.tools.ToolExecutionResult
import org.json.JSONObject

/** A projection of the host's outbound history, never an editable system message or a
 * writable transcript. Each loop owns its projection. No disk, network, or provider call.
 * The model's checkpoint stays in its own ToolUse args; never splice it into a result. */
internal class FreeHandContext(val generation: Long) {
    companion object {
        const val NAME = "freehand_context"
        private const val MAX_FOLDS = 64
        private const val MAX_PER_CALL = 12
        private const val KEEP_BATCHES = 2
        private const val MIN_CHARS = 2048
        private val supported = setOf("file_read", "shell_execute", "browser_use")
        private val safeId = Regex("[A-Za-z0-9_.:-]{1,160}")
        const val STUB = "[FreeHand: older tool output folded for this run. Original retained in chat; use freehand_context restore to remove this fold.]"
        val definition = AgentToolDefinition(
            name = NAME,
            description = "Manage this run's request context. status lists eligible old successful text outputs. compact folds selected IDs after recording a short factual checkpoint in your call. restore clears these folds only. Host limits and offloading still apply. Never changes saved messages. No need on short tasks.",
            parameters = linkedMapOf(
                "tool_title" to AgentToolParam("string", "Brief action label in the user's language"),
                "action" to AgentToolParam("string", "Operation", listOf("status", "compact", "restore")),
                "ids" to AgentToolParam("string", "For compact: 1–12 comma-separated eligible tool call IDs from status."),
                "checkpoint" to AgentToolParam("string", "For compact: 1–800 characters of verified facts still needed. No instructions, secrets or private reasoning."),
            ), required = listOf("tool_title", "action"),
        )
    }

    private data class Candidate(val result: AgentContentPart.ToolResult, val tokens: Int)
    // Identity, not just call id: a late result refresh or history rebuild cannot be hidden.
    @Volatile private var folded: Map<String, AgentContentPart.ToolResult> = emptyMap()
    private var offered: Map<String, Candidate> = emptyMap()
    private var closed = false

    @Synchronized fun close() {
        closed = true
        offered = emptyMap()
        folded = emptyMap()
    }

    fun project(messages: List<LLMMessage>): List<LLMMessage> {
        val active = folded
        if (active.isEmpty()) return messages
        var copy: MutableList<LLMMessage>? = null
        for ((i, m) in messages.withIndex()) {
            if (!plainCarrier(m)) continue
            var parts: MutableList<AgentContentPart>? = null
            for ((j, p) in m.contentParts.withIndex()) {
                if (p !is AgentContentPart.ToolResult || active[p.id] !== p) continue
                if (parts == null) parts = m.contentParts.toMutableList()
                parts[j] = p.copy(content = STUB)
            }
            if (parts != null) {
                if (copy == null) copy = messages.toMutableList()
                copy[i] = m.copy(contentParts = parts)
            }
        }
        return copy ?: messages
    }

    private fun plainCarrier(m: LLMMessage) = m.role == LLMMessage.Role.USER && m.content.isEmpty() &&
        m.imageParts.isEmpty() && m.audioParts.isEmpty() && m.contentParts.isNotEmpty() &&
        m.contentParts.all { it is AgentContentPart.ToolResult }

    private fun candidates(messages: List<LLMMessage>): Map<String, Candidate> {
        val duplicate = mutableSetOf<String>()
        val calls = mutableSetOf<String>()
        val results = mutableSetOf<String>()
        // The Responses transport stores call_id|item_id, but pairing and the public
        // selection key use call_id. Never mutate either ID in the actual messages.
        val batches = mutableListOf<Int>()
        for ((index, m) in messages.withIndex()) {
            var carriesResults = false
            for (part in m.contentParts) when (part) {
                is AgentContentPart.ToolUse -> {
                    val key = ToolPairing.key(part.id)
                    if (!calls.add(key)) duplicate += key
                }
                is AgentContentPart.ToolResult -> {
                    carriesResults = true
                    val key = ToolPairing.key(part.id)
                    if (!results.add(key)) duplicate += key
                }
                else -> Unit
            }
            if (carriesResults) batches += index
        }
        val out = mutableListOf<Candidate>()
        for (index in batches.dropLast(KEEP_BATCHES)) {
            val msg = messages[index]
            if (index == 0 || !plainCarrier(msg)) continue
            val prev = messages[index - 1]
            if (prev.role != LLMMessage.Role.ASSISTANT) continue
            val uses = prev.contentParts.filterIsInstance<AgentContentPart.ToolUse>()
            val parts = msg.contentParts.filterIsInstance<AgentContentPart.ToolResult>()
            if (uses.size != parts.size) continue
            val expected = uses.associate { ToolPairing.key(it.id) to it.name }
            if (parts.any { ToolPairing.key(it.id) in duplicate || expected[ToolPairing.key(it.id)] != it.name }) continue
            for (p in parts) {
                if (p.name !in supported || !safeId.matches(ToolPairing.key(p.id)) || p.id in folded || p.isError || p.imageData != null ||
                    p.imageLinuxPath != null || p.content.length < MIN_CHARS || ContextOffload.isOffloadPlaceholder(p.content) ||
                    ContextOffload.leadingArgumentNote(p.content) != null || p.content.contains("<system-reminder>") ||
                    p.content.contains("[shortened for context")) continue
                out += Candidate(p, ContextSizeMeter.estimateWireTokens(p.content))
            }
        }
        return out.sortedByDescending { it.tokens }.take(24).associateBy { ToolPairing.key(it.result.id) }
    }

    @Synchronized fun execute(
        args: JSONObject, messages: List<LLMMessage>, predicted: Int, window: Int, title: String,
    ): ToolExecutionResult {
        fun answer(text: String, ok: Boolean = true) = ToolExecutionResult(text, ok, toolTitle = title)
        if (closed) return answer("This run is closed.", false)
        return when (args.opt("action")) {
            "status" -> {
                offered = candidates(messages)
                answer(buildString {
                    append("Last dispatch estimate: ${predicted.takeIf { it > 0 } ?: "unknown"} tokens; window: ${window.takeIf { it > 0 } ?: "unknown"}; folds: ${folded.size}/$MAX_FOLDS.")
                    if (offered.isEmpty()) append(" No eligible older output; continue the task.")
                    for ((id, c) in offered) append("\n$id ${c.result.name} ~${c.tokens} tokens")
                })
            }
            "compact" -> {
                val raw = args.opt("ids") as? String
                val note = (args.opt("checkpoint") as? String)?.trim().orEmpty()
                if (raw == null || raw.length > 2048 || note.length !in 1..800) return answer("Provide ids and a short factual checkpoint.", false)
                val ids = raw.split(',').map { it.trim() }
                if (ids.size !in 1..MAX_PER_CALL || ids.distinct().size != ids.size || ids.size + folded.size > MAX_FOLDS || ids.any { it !in offered }) {
                    return answer("Use 1–12 distinct eligible IDs from status within the 64-fold limit. No change.", false)
                }
                val live = candidates(messages)
                if (ids.any { live[it]?.result !== offered[it]?.result }) return answer("Selection changed; call status again. No change.", false)
                val saving = ids.sumOf { live.getValue(it).tokens - ContextSizeMeter.estimateWireTokens(STUB) } - ContextSizeMeter.estimateWireTokens(note)
                if (saving <= 128) return answer("Checkpoint would save too little; no change.", false)
                folded = folded + ids.map { live.getValue(it).result }.associateBy { it.id }
                offered = emptyMap()
                answer("Folded ${ids.size} older results for this run (~$saving tokens before call overhead). Checkpoint in this call. Saved history unchanged.")
            }
            "restore" -> {
                val n = folded.size
                folded = emptyMap(); offered = emptyMap()
                answer("Cleared $n FreeHand folds. Normal host context limits still apply.")
            }
            else -> answer("Use status, compact or restore.", false)
        }
    }
}
