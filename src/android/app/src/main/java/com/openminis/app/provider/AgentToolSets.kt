package com.openminis.app.provider

import com.openminis.app.data.model.AgentToolDefinition
import com.openminis.app.tools.AgentTools
import org.json.JSONArray
import org.json.JSONObject

/** One slot per VM. Identity of the returned list is stable only while ALL gates match. */
internal class AgentToolSets {
    private data class Gates(
        val images: Boolean, val memory: Boolean, val helper: Boolean, val delegate: Boolean,
        val browser: Boolean, val roster: List<String>, val ask: Boolean, val contextTool: AgentToolDefinition?, val goalTool: AgentToolDefinition?,
    )

    private var last: Pair<Gates, BuiltIns>? = null

    @Synchronized
    fun resolve(
        images: Boolean, memoryEnabled: Boolean, isHelper: Boolean, delegateEnabled: Boolean,
        browserEnabled: Boolean, rosterNames: List<String>, userAskExposed: Boolean,
        contextTool: AgentToolDefinition? = null, goalTool: AgentToolDefinition? = null,
    ): List<AgentToolDefinition> {
        val gates = Gates(images, memoryEnabled, isHelper, delegateEnabled, browserEnabled, rosterNames, userAskExposed, contextTool.takeUnless { isHelper }, goalTool.takeUnless { isHelper })
        last?.let { if (it.first == gates) return it.second }
        val frozen = gates.copy(roster = rosterNames.toList())
        val definitions = AgentTools.makeAgentTools(
            supportsImageInput = images, memoryEnabled = memoryEnabled, isHelper = isHelper,
            delegateEnabled = delegateEnabled, browserEnabled = browserEnabled,
            rosterNames = frozen.roster, userAskExposed = userAskExposed,
        ).map { it.forPhone() }
        val active = frozen.contextTool?.let { definitions + it } ?: definitions
        return BuiltIns(frozen.goalTool?.let { active + it } ?: active).also { last = frozen to it }
    }
}

/** Adapt only built-in definitions, never external schemas or their argument values. */
private fun AgentToolDefinition.forPhone(): AgentToolDefinition = when (name) {
    "shell_execute" -> copy(
        description = "Run /system/bin/sh -c on the phone (Android toybox, app UID after chroot). " +
            "Use relative paths or \"\$MINIS_WORKSPACE\". Fresh process; output captured. Default timeout 900 s.",
        parameters = parameters.mapValues { (key, p) -> when (key) {
            "tool_title" -> p.copy(description = "A concise 5-10 word action label in the user's language.")
            "timeout" -> p.copy(description = "Timeout in seconds (default 900, maximum 3600).")
            else -> p
        } },
    )
    "file_read", "file_write", "file_edit", "read_image" -> copy(
        description = description.replace("the Linux filesystem", "the phone filesystem"),
        parameters = parameters.mapValues { (key, p) ->
            if (key != "path") p else p.copy(description = if (name == "read_image")
                "Absolute app path or minis:// URL (e.g. minis://attachments/chart.png)"
            else "Absolute app path (e.g. /var/minis/workspace/data.csv)")
        },
    )
    else -> this
}

/** Preserve all user text. Only an old, app-owned identity sentence can carry a stale runtime. */
internal fun nativeIdentity(identity: String): String {
    val old = " on an Android device with a fully functional Linux "
    val start = identity.indexOf(old)
    if (start < 0 || start > identity.substringBefore('\n').length) return identity
    val end = identity.indexOf(").", start)
    if (end < 0 || end > identity.substringBefore('\n').length) return identity
    return identity.replaceRange(start, end + 1, " on an Android device")
}

internal enum class ToolDialect { CHAT, RESPONSES, GEMINI, ANTHROPIC, ANTHROPIC_HOUR }

/** Cache only app-owned definitions, never arbitrary caller-supplied maps/lists.
 * The private request writers treat the array and its children as read-only. Each
 * Anthropic variant owns its final breakpoint; never patch an array after publication. */
private class BuiltIns(private val items: List<AgentToolDefinition>) : AbstractList<AgentToolDefinition>() {
    override val size get() = items.size
    override fun get(index: Int) = items[index]
    private val wire = arrayOfNulls<JSONArray>(ToolDialect.entries.size)

    @Synchronized
    fun rendered(format: ToolDialect): JSONArray = wire[format.ordinal]
        ?: items.renderTools(format).also { wire[format.ordinal] = it }
}

internal fun List<AgentToolDefinition>.wireTools(format: ToolDialect): JSONArray =
    (this as? BuiltIns)?.rendered(format) ?: renderTools(format)

private fun List<AgentToolDefinition>.renderTools(format: ToolDialect): JSONArray {
    val array = JSONArray()
    for ((index, tool) in withIndex()) {
        array.put(when (format) {
            ToolDialect.CHAT -> tool.toOpenAIJson()
            ToolDialect.RESPONSES -> tool.toResponsesAPIJson()
            ToolDialect.GEMINI -> tool.toGeminiJson()
            ToolDialect.ANTHROPIC, ToolDialect.ANTHROPIC_HOUR -> tool.toAnthropicJson().apply {
                put("eager_input_streaming", true)
                if (index == lastIndex) put("cache_control", JSONObject().apply {
                    put("type", "ephemeral")
                    if (format == ToolDialect.ANTHROPIC_HOUR) put("ttl", "1h")
                })
            }
        })
    }
    return array
}
