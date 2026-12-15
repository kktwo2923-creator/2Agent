package com.openminis.app.data.repository

import java.io.File
import java.util.PriorityQueue

/** A search is local to a write, never a sliding window across unrelated writes.
 * File order breaks score ties. Read once, keep only witnesses and a bounded top set.
 * No prompt/keyword index is retained after a request, even across two sessions. */
internal object MemorySearch {
    private const val NOTE = "\n\n[Truncated: use narrower keywords or open the dated file.]"
    private const val MAX_TERMS = 16
    private const val MAX_TERM_LENGTH = 192
    private const val MAX_ROWS = 60
    private const val BLOCK = 8192
    private data class Hit(val label: String, val line: Long, val excerpt: String, val score: Int, val order: Long)
    private val ranking = compareByDescending<Hit> { it.score }.thenBy { it.order }
    private val stamp = Regex("""<!-- [0-9]{4}-[0-9]{2}-[0-9]{2} [0-9]{2}:[0-9]{2}:[0-9]{2} -->[ \t]*""")

    /** Also bound physical lines: the editable file may contain a single huge line.
     * Preserve a tail across blocks so that a term split by the boundary is found. */
    private fun scan(file: File, overlap: Int, consume: (Long, Boolean, String) -> Unit) {
        file.bufferedReader().use { reader ->
            val buf = CharArray(BLOCK)
            val line = StringBuilder(BLOCK + 1)
            var number = 1L
            var first = true
            var cr = false
            fun flush(end: Boolean) {
                if (line.isNotEmpty()) consume(number, first, line.toString())
                if (end) { line.setLength(0); first = true; number++ }
                else {
                    var cut = line.length - overlap
                    if (line[cut].isLowSurrogate()) cut--
                    line.delete(0,cut); first = false
                }
            }
            while (true) {
                if (Thread.currentThread().isInterrupted) throw java.io.InterruptedIOException()
                val n = reader.read(buf)
                if (n < 0) break
                for (i in 0 until n) {
                    val c = buf[i]
                    if (cr && c == '\n') { cr = false; continue }
                    cr = c == '\r'
                    if (cr || c == '\n') { flush(true); continue }
                    if (number == 1L && first && line.isEmpty() && c == '\uFEFF') continue
                    line.append(c)
                    if (line.length >= BLOCK && !c.isHighSurrogate()) flush(false)
                }
            }
            flush(true)
        }
    }

    private class Match(private val terms: List<String>) {
        val rows = linkedMapOf<Pair<Long, String>, String>()
        private val satisfied = BooleanArray(terms.size)
        private var n = 0
        private var first: String? = null
        private var header = false
        private var same = false
        private var previous: String? = null
        private var next = false
        private var firstLine = 0L
        private var latest = 0L

        fun feed(no: Long, part: String) {
            val firstText = previous == null
            var count = 0
            val offsets = ArrayList<Int>()
            for (i in terms.indices) {
                val at = part.indexOf(terms[i], ignoreCase = true)
                if (at < 0) continue
                count++
                if (!satisfied[i]) {
                    satisfied[i] = true; n++
                    if (firstLine == 0L) firstLine = no
                    latest = no
                    offsets.add(at)
                }
            }
            val together = count == terms.size
            if (together && !same) {
                same = true
                if (offsets.size != terms.size) {
                    offsets.clear(); for (term in terms) offsets.add(part.indexOf(term,ignoreCase=true))
                }
            }
            if (firstText) first = MemoryText.cap(part, 212)
            if (offsets.isNotEmpty()) {
                if (firstText || part.startsWith("#")) header = true
                if (previous != null && rows.size < MAX_TERMS && firstLine == no) {
                    rows[no-1 to "previous"] = previous!!
                }
                var end = -1
                for (at in offsets.sorted()) {
                    if (at < end) continue
                    var from = (at-90).coerceAtLeast(0)
                    if (part[from].isLowSurrogate() && from > 0) from--
                    end = (at + MAX_TERM_LENGTH + 104).coerceAtMost(part.length)
                    if (end < part.length && part[end].isLowSurrogate()) end++
                    val snippet = (if(from>0) "…" else "") + part.substring(from,end) + (if(end<part.length) "…" else "")
                    rows[no to snippet] = snippet
                }
                next = true
            } else if (next && part.isNotBlank()) {
                if (rows.size < MAX_TERMS + 2 && no != latest) rows[no to "after"] = MemoryText.cap(part, 240)
                next = false
            }
            if (part.isNotBlank()) previous = if (part.length > 256) MemoryText.cap(part, 240) else part
        }

        fun result(label: String, order: Long): Hit? {
            if (n != terms.size) return null
            val score = (if (same) 80 else 0) + (if (header) 25 else 0) +
                (if (label == "GLOBAL.md") 8 else 0) + (15 - (latest - firstLine).coerceAtMost(15).toInt())
            val text = rows.values.distinct().toMutableList()
            val heading = first
            if (!heading.isNullOrBlank() && heading.startsWith("#") && text.none { it.startsWith(heading) }) text.add(0,heading)
            return Hit(label, firstLine, text.joinToString("\n"), score, order)
        }
    }

    fun get(dir: File, query: String, all: Boolean): String {
        if (query.length > 4096) return "Query too long. Please narrow the keywords."
        val terms = MemoryText.terms(query)
        if (terms.size > MAX_TERMS || terms.any { it.length > MAX_TERM_LENGTH }) {
            return "Use up to 16 distinct keywords of at most 192 characters each."
        }
        val files = buildList {
            val global = File(dir, "GLOBAL.md")
            if (all && MemoryText.readable(global) && global.length() > 0) add(global)
            addAll(MemoryText.dailyFiles(dir))
        }
        if (files.isEmpty()) return "No memory files found."
        if (terms.isEmpty()) return preview(files)
        val top = PriorityQueue<Hit>(MAX_ROWS,ranking.reversed())
        val seen = hashSetOf<String>()
        var order = 0L
        var truncated = false
        var unreadable = false
        for (file in files) {
            if (Thread.currentThread().isInterrupted) throw java.io.InterruptedIOException()
            var match = Match(terms)
            fun submit() {
                val candidate = match.result(file.name,order++) ?: return
                if (!seen.add(candidate.excerpt)) return
                top.add(candidate)
                if (top.size > MAX_ROWS) {
                    truncated = true
                    seen.remove(top.remove().excerpt)
                }
            }
            try {
                scan(file, maxOf(256,terms.maxOf { it.length })) { row, beginning, part ->
                    if (beginning && part.startsWith("<!--") && stamp.matches(part)) {
                        submit(); match = Match(terms)
                    } else match.feed(row,part)
                }
                submit()
            } catch (e: java.io.InterruptedIOException) { throw e }
            catch (_: java.io.IOException) { unreadable = true }
            catch (_: SecurityException) { unreadable = true }
        }
        if (top.isEmpty()) return if (unreadable) "No matches in readable memory files. Some sources unavailable."
            else "No matches found for keywords: ${terms.joinToString(", ")}".let { MemoryText.cap(it,1024) }
        val out = StringBuilder()
        var lines = 0
        var left = MemoryText.OUTPUT - MemoryText.bytes(NOTE) - 64
        for (hit in top.sortedWith(ranking)) {
            val value = (if (out.isEmpty()) "" else "\n\n") + "[${hit.label}:${hit.line}]\n" + hit.excerpt
            val n = value.count { it == '\n' } + if (out.isEmpty()) 1 else 0
            val bytes = MemoryText.bytes(value)
            if (bytes > left || lines+n > MAX_ROWS-2) {
                truncated = true
                if (out.isEmpty()) out.append(MemoryText.cap(value.lineSequence().take(MAX_ROWS-2).joinToString("\n"),left))
                break
            }
            out.append(value); left -= bytes; lines += n
        }
        if (truncated) out.append(NOTE)
        if (unreadable) out.append("\n[Some sources unavailable.]")
        return MemoryText.cap(out.toString(),MemoryText.OUTPUT)
    }

    private fun preview(files: List<File>): String {
        val out = StringBuilder()
        var left = MemoryText.OUTPUT - MemoryText.bytes(NOTE)
        var lines = 498
        var clipped = false
        for (file in files) {
            val label = (if (out.isNotEmpty()) "\n\n" else "") + "[${file.name}]\n"
            val bytes = MemoryText.bytes(label)
            val room = lines - label.count { it == '\n' }
            if (room < 1 || left - bytes < 8) { clipped = true; break }
            val part = MemoryText.preview(file, left - bytes, room) ?: continue
            out.append(label).append(part.text)
            left -= bytes + MemoryText.bytes(part.text)
            lines = room - part.text.count { it == '\n' || it == '\r' } - 1
            if (part.shortened) { clipped = true; break }
        }
        if (clipped) out.append(NOTE)
        return out.toString().ifEmpty { "No memory files found." }
    }
}
