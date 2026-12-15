package com.openminis.app.network

import org.json.JSONObject

/** Android's JSONObject alone accepts comments, bare keys, single quotes, trailing
 * text, octal numbers and duplicate keys. Reject those BEFORE materializing it.
 * Don't put the rejected input in an exception (including assertion messages). */
internal class RecoveryJson(private val source: String) {
    private var i = 0
    private fun peek() = source.getOrNull(i) ?: '\u0000'
    private fun ws() { while (peek() in " \r\n\t") i++ }
    private fun take(c: Char): Boolean {
        if (peek() != c) return false
        i++
        return true
    }
    private fun string(key: Boolean): String {
        val start = i
        require(take('"'))
        while (!take('"')) {
            require(peek() >= ' ')
            if (take('\\')) {
                if (take('u')) repeat(4) {
                    require(peek() in "0123456789abcdefABCDEF")
                    i++
                } else {
                    require(peek() in "\"\\/bfnrt")
                    i++
                }
            } else i++
        }
        // Normalize escaped key spellings so e.g. "a" and "\u0061" conflict.
        if (!key) return ""
        val raw = source.substring(start + 1, i - 1)
        return if ('\\' in raw) org.json.JSONArray("[\"$raw\"]").getString(0) else raw
    }
    private fun digits() {
        require(peek() in '0'..'9')
        while (peek() in '0'..'9') i++
    }
    private fun number() {
        val start = i
        take('-')
        if (!take('0')) digits()
        if (take('.')) digits()
        if (take('e') || take('E')) {
            if (!take('+')) take('-')
            digits()
        }
        require(source.substring(start, i).toDoubleOrNull()?.isFinite() == true)
    }
    private fun value(depth: Int) {
        require(depth <= 96)
        ws()
        when {
            take('{') -> {
                ws()
                if (take('}')) return
                val keys = HashSet<String>()
                do {
                    ws()
                    require(keys.add(string(true)))
                    ws()
                    require(take(':'))
                    value(depth + 1)
                    ws()
                } while (take(','))
                require(take('}'))
            }
            take('[') -> {
                ws()
                if (take(']')) return
                do { value(depth + 1); ws() } while (take(','))
                require(take(']'))
            }
            peek() == '"' -> string(false)
            source.startsWith("true", i) || source.startsWith("null", i) -> i += 4
            source.startsWith("false", i) -> i += 5
            else -> number()
        }
    }
    fun parse(): JSONObject {
        ws()
        require(peek() == '{')
        value(0)
        ws()
        require(i == source.length)
        return JSONObject(source)
    }
}
