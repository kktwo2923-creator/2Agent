package com.openminis.app.network

import com.openminis.app.data.model.AgentToolDefinition
import com.openminis.app.data.model.LLMStreamChunk
import org.json.JSONArray
import org.json.JSONObject

internal fun JSONObject.stringField(key: String) = (opt(key) as? String)?.takeIf { it.isNotBlank() }
    ?: throw IllegalArgumentException("missing field")

/** No ToolUseStart, ToolInputDelta or ToolCallComplete escapes before the WHOLE batch
 * has a protocol terminal, exact, unique identities and strict, unrepaired objects. */
internal class RecoveryTools(allowed: List<AgentToolDefinition>) {
    private val required = allowed.associate { it.name to it.required }
    private class Tool(val id: String, val name: String, val item: String? = null, val index: Int? = null) {
        val args = StringBuilder()
        var finalArgs: String? = null
        var done = false
        fun confirm(raw: String) {
            require(!done && (args.isEmpty() || args.toString() == raw) && (finalArgs == null || finalArgs == raw))
            finalArgs = raw
        }
    }
    private val chat = sortedMapOf<Int, Tool>()
    private val responses = linkedMapOf<String, Tool>()
    private val ids = HashSet<String>()
    val pending get() = chat.isNotEmpty() || responses.isNotEmpty()
    private fun register(t: Tool): Tool {
        require(t.name in required && ids.add(t.id) && t.id.none { it.isWhitespace() || it.isISOControl() || it == '|' })
        return t
    }
    private fun verified(t: Tool): LLMStreamChunk.ToolCallComplete {
        val raw = if (t.item == null) t.args.toString() else requireNotNull(t.finalArgs)
        val obj = RecoveryJson(raw).parse()
        require(required.getValue(t.name).all { obj.has(it) && !obj.isNull(it) })
        val id = if (t.item == null) t.id else "${t.id}|${t.item}"
        return LLMStreamChunk.ToolCallComplete(id, t.name, obj)
    }

    fun chatDelta(calls: JSONArray) {
        val indices = mutableSetOf<Int>()
        for (i in 0 until calls.length()) {
            val call = calls.getJSONObject(i)
            val idx = call.opt("index") as? Int ?: error("missing tool index")
            require(idx >= 0 && indices.add(idx))
            if (!call.isNull("type")) require(call.opt("type") == "function")
            val fn = call.getJSONObject("function")
            val t = chat.getOrPut(idx) { register(Tool(call.stringField("id"), fn.stringField("name"))) }
            if (!call.isNull("id")) require(call.opt("id") == t.id)
            if (!fn.isNull("name")) require(fn.opt("name") == t.name)
            if (!fn.isNull("arguments")) t.args.append(fn.opt("arguments") as String)
        }
    }
    fun finishChat(reason: String): List<LLMStreamChunk.ToolCallComplete> {
        require((reason == "tool_calls") == chat.isNotEmpty())
        return chat.entries.mapIndexed { i, (idx, t) -> require(i == idx); verified(t) }
    }

    private fun match(t: Tool, item: JSONObject, outputIndex: Int?) {
        require(item.stringField("call_id") == t.id && item.stringField("name") == t.name)
        require(t.index == null || outputIndex == null || t.index == outputIndex)
        if (item.has("status")) require(item.opt("status") == "completed")
    }
    fun responseEvent(event: JSONObject, type: String) {
        val idx = if (event.has("output_index")) (event.opt("output_index") as Int).also { require(it >= 0) } else null
        when (type) {
            "response.output_item.added", "response.output_item.done" -> {
                val item = event.getJSONObject("item")
                if (item.stringField("type") != "function_call") {
                    require((item.opt("id") as? String)?.let { it in responses } != true && item.opt("type") != "custom_tool_call")
                    return
                }
                val id = item.stringField("id")
                require(id.none { it.isWhitespace() || it.isISOControl() || it == '|' })
                if (type.endsWith("added")) {
                    require(id !in responses && (idx == null || responses.values.none { it.index == idx }))
                    val t = register(Tool(item.stringField("call_id"), item.stringField("name"), id, idx))
                    if (!item.isNull("arguments")) t.args.append(item.opt("arguments") as String)
                    responses[id] = t
                } else {
                    val t = responses.getValue(id)
                    match(t, item, idx)
                    t.confirm(item.stringField("arguments"))
                    t.done = true
                }
            }
            "response.function_call_arguments.delta", "response.function_call_arguments.done" -> {
                val t = responses.getValue(event.stringField("item_id"))
                require(!t.done && t.finalArgs == null && (t.index == null || idx == null || t.index == idx))
                if (!event.isNull("name")) require(event.opt("name") == t.name)
                if (type.endsWith("delta")) t.args.append(event.opt("delta") as String)
                else t.confirm(event.stringField("arguments"))
            }
        }
    }

    fun finishResponses(response: JSONObject): List<LLMStreamChunk.ToolCallComplete> {
        require(response.stringField("status") == "completed" && response.isNull("error") && response.isNull("incomplete_details"))
        val output = if (response.has("output")) response.getJSONArray("output") else JSONArray()
        val confirmed = mutableSetOf<String>()
        var refusal = false
        for (i in 0 until output.length()) {
            val item = output.getJSONObject(i)
            when (item.stringField("type")) {
                "function_call" -> {
                    val id = item.stringField("id")
                    val t = responses.getValue(id)
                    require(confirmed.add(id) && t.done)
                    match(t, item, i)
                    require(item.stringField("arguments") == t.finalArgs)
                }
                "message" -> {
                    val parts = item.optJSONArray("content") ?: continue
                    for (j in 0 until parts.length()) {
                        if (parts.getJSONObject(j).opt("type") == "refusal") refusal = true
                    }
                }
                "custom_tool_call" -> error("unsupported tool")
            }
        }
        require(confirmed == responses.keys && !(refusal && pending))
        return confirmed.map { verified(responses.getValue(it)) }
    }
}
