package com.openminis.app.ui.chat

/** Pure UI budgets. These never time out a request, drop a token or change tool order. */
internal object ChatPacing {
    // Count the entire bubble, not just this tool round. The first delta, tool boundary
    // and final snapshot bypass the time gate. Retain the CPU guard for very large traces.
    fun interval(length: Int): Long = when {
        length < 500 -> 64L
        length < 2_000 -> 96L
        length < 8_000 -> 120L
        length < 16_000 -> 160L
        length < 32_000 -> 200L
        length < 64_000 -> 240L
        length < 128_000 -> 320L
        length < 256_000 -> 480L
        else -> 800L
    }

    fun ready(length: Int, delta: String, since: Long, pending: Int, first: Boolean): Boolean =
        first || since >= interval(length) ||
            (length < 5_000 && pending >= 50 && since >= 32L && '\n' in delta)

    /** Only an insertion of exactly one newline can be Enter. Checking the caret
     * first avoids recounting both strings for every key, including CJK composition. */
    fun insertedEnter(old: String, new: String, caret: Int): Boolean {
        if (new.length != old.length + 1 || caret !in 1..new.length || new[caret - 1] != '\n') return false
        return old.regionMatches(0, new, 0, caret - 1) &&
            old.regionMatches(caret - 1, new, caret, new.length - caret)
    }

    /** More than 1000 nonempty English words need at least 2001 characters.
     * For a small true append the common-prefix scan would see exactly the suffix. */
    fun noFold(old: String, new: String): Boolean {
        val delta = new.length - old.length
        return delta <= 0 || new.length <= 1200 || delta <= 1200 && new.startsWith(old)
    }

    /** Match the original four separators exactly, without split's list and strings. */
    fun longPaste(text: String): Boolean {
        if (text.length <= 1200) return false
        var letters = 0
        var words = 0
        var sep = true
        for (c in text) {
            if (c in 'A'..'Z' || c in 'a'..'z') letters++
            val gap = c == ' ' || c == '\t' || c == '\n' || c == '\r'
            if (sep && !gap && ++words > 1000) return true
            sep = gap
        }
        return letters <= text.length / 2
    }
}
