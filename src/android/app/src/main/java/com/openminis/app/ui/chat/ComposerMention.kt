package com.openminis.app.ui.chat

/** Called for every IME and selection update. All offsets are UTF-16 offsets. */
internal object ComposerMention {
    // Short tokens (and whitespace immediately before the cursor) should never
    // trigger a search through the rest of a long draft.
    private const val LOCAL = 48

    fun anchor(text: String, caret: Int): Int {
        var i = caret.coerceIn(0, text.length)
        var limit = (i - maxOf(LOCAL, text.length / 8)).coerceAtLeast(0)
        while (true) {
            while (i > limit) {
                val c = text[--i]
                if (c == '@' || c == '＠') {
                    return if (i == 0 || text[i - 1].isWhitespace()) i else -1
                }
                if (c.isWhitespace()) return -1
            }
            if (i == 0) return -1
            // For long unbroken CJK prose, avoid per-char Unicode whitespace
            // classification. Search the remaining prefix only when its cost
            // is proportional to the token already scanned. Otherwise a short
            // paragraph near the end of a huge draft could regress badly.
            val ascii = text.indexOf('@')
            if (ascii < 0 || ascii >= i) {
                val wide = text.indexOf('＠')
                if (wide < 0 || wide >= i) return -1
            }
            limit = 0 // A possible marker: inspect all remaining boundaries.
        }
    }

    /** A draft may have changed externally since the menu was shown. Never
     * replace arbitrary text using a stale anchor (including anchor == length). */
    fun commit(text: String, caret: Int, expected: Int, query: String, path: String): Pair<String, Int> {
        if (expected !in text.indices || caret !in (expected + 1)..text.length ||
            caret - expected - 1 != query.length || anchor(text, caret) != expected ||
            !text.regionMatches(expected + 1, query, 0, query.length)
        ) return text to caret
        var end = caret
        while (end < text.length && !text[end].isWhitespace()) end++
        val result = buildString(text.length - (end - expected) + path.length + 2) {
            append(text, 0, expected)
            append('@').append(path).append(' ')
            append(text, end, text.length)
        }
        return result to (expected + path.length + 2)
    }

    /** A selection/composition-only change needn't allocate another identical filter. */
    fun filter(text: String, start: Int, end: Int, previous: String): String =
        if (previous.length == end - start && text.regionMatches(start, previous, 0, previous.length)) {
            previous
        } else {
            text.substring(start, end)
        }
}
