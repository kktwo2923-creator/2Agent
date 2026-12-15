package com.openminis.app.data.repository

/** Priority selects membership, not XML order. Never cache session eligibility.
 * Each request supplies only its enabled and selected descriptors. No context, bodies,
 * scores or DB references are retained here. Visible field changes must always win. */
internal class SkillRowCache(private val render: (String, String, String, String) -> String) {
    private data class Key(val id: String, val name: String, val description: String, val triggers: String)
    private val rows = object : LinkedHashMap<Key, String>(40, .75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Key, String>?) = size > 32
    }

    @Synchronized
    fun row(id: String, name: String, description: String, triggers: List<String>): String {
        val hint = SkillPromptText.triggersText(triggers)
        val small = id.length <= 160 && name.length <= 256 && description.length <= 4096 &&
            hint.length <= 256 && triggers.size <= 32 && triggers.all { it.length <= 128 }
        val key = if (small) Key(id, name, description, hint) else null
        if (key != null) rows[key]?.let { return it }
        val built = render(id, name, description, hint)
        if (key != null) rows[key] = built
        return built
    }
}

internal object StablePrompt {
    fun <T> selected(items: List<T>, id: (T) -> String): List<T> = items.sortedBy(id)

    /** Preserve every selected log and its in-file order. The log receiving writes
     * goes last so a single edit does not invalidate the previous days' prefix. */
    fun dailyBody(newestFirst: List<String>): String = newestFirst.asReversed().joinToString("\n\n")

    /** Match take(limit) on String.lines() including lone CR and the empty final line.
     * Do not manufacture an array of the entire (possibly very large) daily log. */
    fun preview(content: String, limit: Int): String {
        require(limit > 0)
        var start = 0
        var offset = 0
        var lines = 1
        var cut = content.length
        var hasCR = false
        while (offset < content.length) {
            val c = content[offset++]
            if (c != '\n' && c != '\r') continue
            start = offset - 1
            if (lines == limit) cut = start
            if (c == '\r') {
                if (lines < limit) hasCR = true
                if (content.getOrNull(offset) == '\n') offset++
            }
            lines++
        }
        val raw = content.substring(0, cut)
        val body = if (hasCR) raw.replace("\r\n", "\n").replace('\r', '\n') else raw
        return if (lines <= limit) body else "$body\n... (${lines - limit} more lines, use memory_get to search)"
    }
}
