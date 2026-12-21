package com.openminis.app.network

import com.openminis.app.data.model.AgentToolDefinition
import com.openminis.app.data.model.LLMStreamChunk
import com.openminis.app.data.model.LLMUsage
import com.openminis.app.network.RecoveryContext.Stage
import com.openminis.app.provider.openai.ReasoningDetails
import com.openminis.app.provider.openai.ThinkPrefixStreamParser
import java.io.BufferedReader
import java.io.IOException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.json.JSONObject

internal class RecoveryStream(
    private val chat: Boolean,
    tools: List<AgentToolDefinition>,
    private val ctx: RecoveryContext,
    private val attempt: RecoveryAttempt,
    private val usage: (JSONObject) -> LLMUsage,
    private val send: suspend (LLMStreamChunk) -> Unit,
) {
    private val batch = RecoveryTools(tools)
    private val think = ThinkPrefixStreamParser()
    private val reasoning = StringBuilder()
    private var sawReasoning = false
    private var visible = false
    private var refusal = false
    private var reason: String? = null
    private var streamId: String? = null
    private var verified = emptyList<LLMStreamChunk.ToolCallComplete>()

    private fun output() {
        if (!ctx.output) { ctx.output = true; ctx.record(Stage.OUTPUT) }
    }
    private suspend fun text(s: String) {
        if (s.isEmpty()) return
        output()
        if (!visible && s.isNotBlank()) { visible = true; ctx.record(Stage.TEXT) }
        send(LLMStreamChunk.Text(s))
    }
    private suspend fun thought(s: String) {
        if (s.isEmpty()) return
        output()
        if (chat) reasoning.append(s)
        send(LLMStreamChunk.ThinkingDelta(s))
    }
    private fun identity(id: Any?) {
        if (id !is String || id.isEmpty()) return
        require(streamId == null || streamId == id)
        streamId = id
    }

    private suspend fun chatEvent(event: JSONObject) {
        identity(event.opt("id"))
        val choices = event.optJSONArray("choices")
        if (choices != null && choices.length() > 0) {
            require(reason == null && choices.length() == 1)
            val c = choices.getJSONObject(0)
            require(c.isNull("error") && (!c.has("index") || c.opt("index") == 0))
            val d = if (c.isNull("delta")) JSONObject() else c.getJSONObject("delta")
            require(d.isNull("function_call") && c.isNull("message"))
            val keys = listOf("reasoning_content", "reasoning", "reasoning_text")
            if (keys.any { d.has(it) }) sawReasoning = true
            thought(keys.firstNotNullOfOrNull { (d.opt(it) as? String)?.takeIf(String::isNotEmpty) }.orEmpty())
            ReasoningDetails.parse(d)?.let { sawReasoning = true; thought(it.text) }
            if (!d.isNull("refusal")) refusal = true
            if (!d.isNull("content")) {
                val split = think.feed(d.opt("content") as String)
                thought(split.thinking)
                text(split.visible)
            }
            if (!d.isNull("tool_calls")) {
                batch.chatDelta(d.getJSONArray("tool_calls"))
                if (batch.pending) output()
            }
            if (!c.isNull("finish_reason")) {
                val r = c.stringField("finish_reason")
                require(r in setOf("stop", "tool_calls", "length", "content_filter", "refusal"))
                require(!refusal || !batch.pending)
                reason = if (refusal) "refusal" else r
            }
        } else require(!event.isNull("usage") || choices != null)
        event.optJSONObject("usage")?.let { send(LLMStreamChunk.Usage(usage(it))) }
    }

    private suspend fun responseEvent(event: JSONObject, type: String) {
        val resp = event.optJSONObject("response")
        identity(resp?.opt("id"))
        require(resp == null || resp.isNull("error"))
        when (type) {
            "response.output_text.delta" -> text(event.opt("delta") as String)
            "response.reasoning_text.delta", "response.reasoning_summary_text.delta" -> thought(event.opt("delta") as String)
            "response.refusal.delta", "response.refusal.done" -> refusal = true
            "response.incomplete" -> {
                require(!batch.pending)
                reason = when (resp?.optJSONObject("incomplete_details")?.opt("reason")) {
                    "content_filter" -> "content_filter"
                    "max_output_tokens" -> "length"
                    else -> error("incomplete")
                }
            }
            "response.completed" -> {
                verified = batch.finishResponses(requireNotNull(resp))
                require(!refusal || verified.isEmpty())
                reason = when {
                    refusal -> "refusal"
                    verified.isNotEmpty() -> "tool_use"
                    else -> "stop"
                }
                resp.optJSONObject("usage")?.let { send(LLMStreamChunk.Usage(usage(it))) }
            }
            "response.failed", "response.cancelled", "response.canceled", "error" -> error("stream failed")
            else -> {
                require(type.startsWith("response.") && !type.startsWith("response.custom_tool_call"))
                batch.responseEvent(event, type)
                if (batch.pending) output()
            }
        }
    }

    suspend fun read(reader: BufferedReader) {
        send(LLMStreamChunk.Started)
        val data = StringBuilder()
        var kind = ""
        var first = true
        while (true) {
            currentCoroutineContext().ensureActive()
            val raw = reader.readLine() ?: throw IOException("missing terminal event")
            attempt.lastLine = ctx.clock()
            if (attempt.stall != null) throw IOException("stream timeout")
            val line = if (first) raw.removePrefix("\uFEFF") else raw
            first = false
            if (line.isNotEmpty()) {
                when {
                    line.startsWith("data:") -> {
                        if (data.isNotEmpty()) data.append('\n')
                        data.append(line.substring(5).removePrefix(" "))
                    }
                    line.startsWith("event:") -> kind = line.substring(6).trim()
                    line.startsWith(":") || line.startsWith("id:") || line.startsWith("retry:") -> Unit
                    else -> error("unexpected SSE line")
                }
                continue
            }
            // readLine can return an unterminated last line. Only an actual empty line
            // dispatches the preceding SSE event. EOF never dispatches a pending frame.
            if (data.isEmpty()) { require(kind.isEmpty()); continue }
            val payload = data.toString()
            data.setLength(0)
            if (payload.trim() == "[DONE]") {
                require(chat && reason != null && (kind.isEmpty() || kind == "message"))
                verified = batch.finishChat(requireNotNull(reason))
                break
            }
            val event = RecoveryJson(payload).parse()
            require(event.isNull("error") && kind != "error")
            val type = if (chat) "message" else event.stringField("type")
            require(kind.isEmpty() || kind == "message" || kind == type)
            kind = ""
            if (!attempt.firstEvent) { attempt.firstEvent = true; ctx.record(Stage.EVENT) }
            if (chat) chatEvent(event) else responseEvent(event, type)
            // Responses has no required [DONE]. Do not read beyond the final event.
            if (!chat && reason != null) break
        }
        currentCoroutineContext().ensureActive()
        check(attempt.stall == null)
        attempt.complete = true
        if (chat) {
            val tail = think.finishTurn()
            thought(tail.thinking)
            text(tail.visible)
            if (sawReasoning || reasoning.isNotEmpty()) send(LLMStreamChunk.ReasoningContent(reasoning.toString()))
        }
        // A provider may legally finish a turn after emitting reasoning only.
        // In particular, Chat Completions relays can return a reasoning delta,
        // finish_reason=stop and [DONE] without a visible content delta after a
        // tool result. That is a complete stream, not a transport/protocol
        // failure; let the VM's existing empty-turn policy decide what to do.
        require(
            visible || reasoning.isNotEmpty() || verified.isNotEmpty() ||
                reason == "content_filter" || reason == "refusal" || reason == "length",
        )
        for (call in verified) {
            currentCoroutineContext().ensureActive()
            send(LLMStreamChunk.ToolUseStart(call.id, call.name))
            send(call)
        }
        send(LLMStreamChunk.Finished(requireNotNull(reason)))
        ctx.record(Stage.COMPLETE)
    }
}
