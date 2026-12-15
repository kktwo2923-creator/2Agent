package com.openminis.app.data.repository

import java.io.File
import java.io.InputStreamReader
import java.nio.file.Files
import java.nio.file.LinkOption
import java.time.LocalDate
import java.util.Locale

/** The persona and migration backups share a directory but are never daily logs. */
internal object MemoryText {
    const val OUTPUT = 30 * 1024
    const val GLOBAL = 8192
    const val DAILY = 6144
    const val LINES = 200
    const val DAYS = 30
    const val RECENT = 3
    val marker = Regex("""(?m)^<!-- [0-9]{4}-[0-9]{2}-[0-9]{2} [0-9]{2}:[0-9]{2}:[0-9]{2} -->[ \t]*(?:\r\n|\n|\r|$)""")
    private val dateName = Regex("""[0-9]{4}-[0-9]{2}-[0-9]{2}\.md""")

    fun dailyName(name: String): Boolean = dateName.matches(name) && name.take(4) != "0000" &&
        runCatching { LocalDate.parse(name.substring(0, 10)) }.isSuccess

    fun allowed(name: String) = name == "GLOBAL.md" || name == "SOUL.md" || dailyName(name)
    fun readable(file: File): Boolean = Files.isRegularFile(file.toPath(), LinkOption.NOFOLLOW_LINKS)
    fun dailyFiles(dir: File): List<File> = dir.listFiles()?.filter { dailyName(it.name) && readable(it) }
        ?.sortedByDescending { it.name }.orEmpty()

    fun bytes(s: String) = s.toByteArray(Charsets.UTF_8).size

    /** Exclusive end index at a code point boundary. Avoid allocating the full UTF-8 representation. */
    fun end(text: String, budget: Int, start: Int = 0): Int {
        var i = start
        var left = budget
        while (i < text.length && left > 0) {
            val c = text[i]
            val pair = c.isHighSurrogate() && i + 1 < text.length && text[i + 1].isLowSurrogate()
            left -= when { c.code < 128 -> 1; c.code < 2048 -> 2; pair -> 4; else -> 3 }
            if (left < 0) break
            i += if (pair) 2 else 1
        }
        return i
    }
    fun cap(text: String, budget: Int) = text.substring(0, end(text, budget))

    data class Slice(val text: String, val shortened: Boolean, val originalBytes: Long)

    /** A preview reads at most budget + 1 bytes. A UTF-8 sequence split at the
     * boundary is omitted in full. Re-read on each request: timestamps alone are not revisions. */
    fun preview(file: File, budget: Int, maxLines: Int): Slice? {
        if (!readable(file)) return null
        return try {
            val buffer = ByteArray(budget + 1)
            var n = 0
            file.inputStream().use { input ->
                while (n < buffer.size) {
                    val got = input.read(buffer, n, buffer.size - n)
                    if (got <= 0) break
                    n += got
                }
            }
            if (n == 0) return null
            var limit = minOf(n, budget)
            if (n > budget) while (limit > 0 && buffer[limit].toInt() and 0xc0 == 0x80) limit--
            val raw = String(buffer, 0, limit, Charsets.UTF_8)
            var lines = 1
            var i = 0
            while (i < raw.length) {
                val ch = raw[i]
                if (ch == '\n' || ch == '\r') {
                    if (lines >= maxLines) break
                    if (ch == '\r' && raw.getOrNull(i + 1) == '\n') i++
                    lines++
                }
                i++
            }
            val text = cap(raw.substring(0,i),budget)
            Slice(text, n > limit || text.length < raw.length, maxOf(n.toLong(),file.length()))
        } catch (_: Exception) { null }
    }

    /** Collapses duplicates only while building a prompt. On-disk entries keep their
     * exact timestamp/ordering and can be edited independently. Newer entries win. */
    fun uniqueEntries(raw: String, seen: MutableSet<String>, partial: Boolean): String {
        val m = marker.toPattern().matcher(raw)
        if (!m.find()) return raw
        val out = StringBuilder(raw.length)
        out.append(raw, 0, m.start())
        var start = m.start()
        var body = m.end()
        while (true) {
            val more = m.find()
            val last = if (more) m.start() else raw.length
            val value = raw.substring(body, last).trim()
            if (value.isNotEmpty() && (!more && partial || seen.add(value))) out.append(raw, start, last)
            if (!more) break
            start = m.start(); body = m.end()
        }
        return out.toString()
    }

    fun terms(raw: String): List<String> = raw.split(Regex("[\\s\\p{Z}]+"))
        .filter(String::isNotEmpty).distinctBy { it.lowercase(Locale.ROOT) }
}
