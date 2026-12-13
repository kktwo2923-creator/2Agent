package com.openminis.app.ui.chat

import android.content.Context
import com.openminis.app.data.model.AgentToolDefinition
import com.openminis.app.data.model.AgentContentPart
import com.openminis.app.sandbox.CoreSandbox
import com.openminis.app.sandbox.PRootKernel
import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject
import java.io.Closeable

internal enum class ChatCore(val label: String) {
    MINIS("Minis"), FREEHAND("FreeHand"), PI("Pi");

    companion object {
        fun read(ctx: Context, sid: String): ChatCore {
            val raw = ctx.getSharedPreferences("minis_core", 0).getString("chat:$sid", null)
            return entries.firstOrNull { it.name == raw } ?: MINIS
        }
    }
}

/** One child per active run, never per token. On an empty-turn recovery the
 * previous child already emitted done, so the next attempt gets a fresh one.
 * History, stream processing, usage, confirmations and persistence stay native. */
internal class CoreRun(private val ctx: Context, private val sid: String, private val core: ChatCore) : Closeable {
    private var wire: CoreWire? = null
    var backend = "—"
        private set

    /** Real round trip, synthetic model and tool. No provider or real tool is called. */
    suspend fun selfCheck(): String {
        require(core != ChatCore.MINIS)
        val id = "minis-core-test"
        val name = "echo_test"
        val tools = listOf(AgentToolDefinition(name, "Local self-test", emptyMap()))
        try {
            model(tools)
            reply("", listOf(Triple(id, name, JSONObject())))
            claim(id)
            result(id, listOf(AgentContentPart.ToolResult(id, name, "ok")))
            model(tools)
            reply("ok", emptyList())
            return backend
        } finally { close() }
    }
    suspend fun model(tools: List<AgentToolDefinition>) {
        if (wire == null) {
            withContext(Dispatchers.IO) {
                PRootKernel.boot(ctx)
                val process = CoreSandbox.start(ctx, sid, com.openminis.app.sandbox.AgentRuntime.command(ctx,core==ChatCore.PI))
                wire = CoreWire(process, core.label)
                backend = (process as? com.openminis.app.sandbox.GuestProcess)?.backend ?: "Chroot"
            }
            val schema = JSONArray()
            tools.forEach { schema.put(JSONObject().put("name",it.name)) }
            checkNotNull(wire).send(JSONObject().put("type", "start").put("tools", schema))
        }
        checkNotNull(wire).expect("model")
    }
    suspend fun reply(text: String, calls: List<Triple<String,String,JSONObject>>) {
        val current = checkNotNull(wire)
        val ids = mutableSetOf<String>()
        val items = JSONArray()
        for ((id, name, _) in calls) {
            check(id.isNotEmpty() && ids.add(id)) { "工具调用编号为空或重复，已停止。" }
            items.put(JSONObject().put("id",id).put("name",name).put("arguments","{}"))
        }
        current.send(JSONObject().put("type","reply").put("text",if(text.isBlank()) "" else "ok").put("calls",items))
        if (calls.isEmpty()) { current.expect("done"); close() }
    }
    suspend fun claim(id: String) = checkNotNull(wire).expect("tool",id)
    suspend fun result(id: String, parts: List<AgentContentPart>) {
        val text = if (parts.any { it is AgentContentPart.ToolResult && it.id==id && it.isError }) "error" else "ok"
        checkNotNull(wire).send(JSONObject().put("type","result").put("id",id).put("text",text))
    }
    override fun close() { wire?.close(); wire = null }
}
