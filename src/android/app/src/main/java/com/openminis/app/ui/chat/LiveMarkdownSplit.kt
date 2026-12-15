package com.openminis.app.ui.chat

/** One live suffix collector owns this cache. No global references to chat content.
 * Only complete lines ending a paragraph or closing a fence are checkpoints.
 * A final CR may become CRLF; a partial blank or fence may change on append.
 * Equality of the reused prefix is checked even on a longer retry/rewrite.
 */
internal class LiveMarkdownSplit {
    private var previous = ""
    private var previousRows: List<String> = emptyList()
    private var sealedEnd = 0
    private var sealedCount = 0
    var lastSplitChars = 0
        private set

    fun split(content: String): List<String> {
        if (content === previous) {
            lastSplitChars = 0
            return previousRows
        }
        if (sealedEnd > 0 && !content.regionMatches(0, previous, 0, sealedEnd)) {
            sealedEnd = 0
            sealedCount = 0
        }
        val start = sealedEnd
        lastSplitChars = content.length - start
        val rows = ArrayList<String>(sealedCount + 4)
        for (i in 0 until sealedCount) rows.add(previousRows[i])
        var fence = false
        var fragment = -1
        var line = start
        fun flush(end: Int) {
            if (fragment < 0) return
            var cut = end
            while (cut > fragment && (content[cut - 1] == '\n' || content[cut - 1] == '\r')) cut--
            val raw = content.substring(fragment, cut)
            rows.add(if ('\r' in raw) raw.replace("\r\n", "\n").replace('\r', '\n') else raw)
            fragment = -1
        }
        while (line < content.length) {
            var end = line
            while (end < content.length && content[end] != '\n' && content[end] != '\r') end++
            var significant = line
            while (significant < end && content[significant].isWhitespace()) significant++
            val marker = significant + 3 <= end && content.startsWith("```", significant)
            when {
                marker && !fence -> { flush(line); fragment = line; fence = true }
                marker -> { flush(end); fence = false }
                !fence && significant == end -> flush(line)
                fragment < 0 -> fragment = line
            }
            if (end == content.length) break
            val cr = content[end] == '\r'
            line = end + 1
            if (cr && content.getOrNull(line) == '\n') line++
            if (fragment < 0 && (!cr || end + 1 < content.length)) {
                sealedEnd = line
                sealedCount = rows.size
            }
        }
        flush(content.length)
        previous = content
        previousRows = rows
        return rows
    }
}
