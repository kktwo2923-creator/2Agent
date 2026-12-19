package com.openminis.app.agent.groups

import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.nio.charset.CharacterCodingException

/**
 * JSON file store for Agent Groups. One metadata file and one transcript file per
 * group live in [dir], named `group-<id>.json` / `messages-<id>.json`.
 *
 * - Group metadata is written through a temp file + atomic rename so a kill
 *   mid-write cannot leave a truncated group file behind.
 * - Transcripts use an append-only NDJSON log with an in-memory cache: appending
 *   a message is O(1) instead of re-encoding the whole conversation. When the log
 *   grows past [MAX_MESSAGES] + [TRIM_HEADROOM] it is compacted back to
 *   [MAX_MESSAGES], amortizing the rewrite.
 * - Transcripts written by the earlier single-JSON-array format are migrated on
 *   first read; an unreadable legacy array is renamed `.corrupt` rather than
 *   silently mixed with new lines.
 * - Ids read from disk must be safe path segments; corrupted or foreign files
 *   are ignored rather than letting a crafted id escape [dir].
 *
 * The message cache assumes one store instance per process (the app uses the
 * singleton in [AgentGroupRepositoryProvider]); tests create a new instance to
 * simulate a restart and read from disk.
 */
class AgentGroupFileStore(private val dir: File) : AgentGroupStore {
    // Share the monitor used by AgentGroupStore.updateExisting: a concurrent delete
    // must not be undone by a late read-modify-write of usage or member settings.
    private val lock = this
    private val messageCache = HashMap<String, MutableList<GroupMessage>>()

    private fun safeId(id: String): Boolean =
        id.isNotEmpty() && id.length <= 80 && id != "." && id != ".." && !id.contains("..") &&
            id.all { it.isLetterOrDigit() || it == '-' || it == '_' || it == '.' }

    private fun groupFile(id: String) = File(dir, "group-$id.json")

    private fun messagesFile(id: String) = File(dir, "messages-$id.json")

    private fun readText(file: File): String? = runCatching {
        if (file.isFile) file.readText(Charsets.UTF_8) else null
    }.getOrNull()

    private fun writeAtomic(file: File, text: String) {
        if (!dir.exists()) dir.mkdirs()
        val tmp = File(dir, file.name + ".tmp")
        tmp.writeText(text, Charsets.UTF_8)
        if (!tmp.renameTo(file)) {
            // Some filesystems refuse rename onto an existing target; fall back to a
            // direct write and remove the temp file so the directory stays tidy.
            file.writeText(text, Charsets.UTF_8)
            tmp.delete()
        }
    }

    private fun writeLines(file: File, messages: List<GroupMessage>) {
        if (!dir.exists()) dir.mkdirs()
        val text = buildString(messages.size * 96) {
            for (message in messages) {
                append(AgentGroupCodec.encodeMessageLine(message))
                append('\n')
            }
        }
        writeAtomic(file, text)
    }

    override fun groups(): List<AgentGroup> = synchronized(lock) {
        val files = dir.listFiles { f -> f.isFile && f.name.startsWith("group-") && f.name.endsWith(".json") }
            ?: return emptyList()
        val out = ArrayList<AgentGroup>(files.size)
        for (file in files) {
            val id = file.name.removePrefix("group-").removeSuffix(".json")
            if (!safeId(id)) continue
            val raw = readText(file) ?: continue
            val group = AgentGroupCodec.decodeGroup(raw) ?: continue
            if (group.id != id) continue
            out.add(group)
        }
        out.sortByDescending { it.updatedAt }
        out
    }

    override fun group(id: String): AgentGroup? = synchronized(lock) {
        if (!safeId(id)) return null
        val raw = readText(groupFile(id)) ?: return null
        AgentGroupCodec.decodeGroup(raw)?.takeIf { it.id == id }
    }

    override fun save(group: AgentGroup) = synchronized(lock) {
        require(safeId(group.id)) { "非法群组 id。" }
        writeAtomic(groupFile(group.id), AgentGroupCodec.encodeGroup(group))
        Unit
    }

    override fun delete(id: String) = synchronized(lock) {
        if (!safeId(id)) return
        messageCache.remove(id)
        groupFile(id).delete()
        messagesFile(id).delete()
        File(dir, messagesFile(id).name + ".corrupt").delete()
        Unit
    }

    override fun messages(groupId: String): List<GroupMessage> = synchronized(lock) {
        if (!safeId(groupId)) return emptyList()
        val all = loadMessages(groupId)
        if (all.size <= MAX_MESSAGES) all.toList() else all.subList(all.size - MAX_MESSAGES, all.size).toList()
    }

    /**
     * Reads only the tail of the log, so a home-screen preview never parses (or caches)
     * thousands of lines just to show the newest one.
     */
    override fun lastMessage(groupId: String): GroupMessage? = synchronized(lock) {
        if (!safeId(groupId)) return null
        messageCache[groupId]?.let { return it.lastOrNull() }
        val file = messagesFile(groupId)
        if (!file.isFile) return null
        try {
            RandomAccessFile(file, "r").use { input ->
                val length = input.length()
                if (length == 0L) return null
                val block = ByteArray(minOf(length, TAIL_BLOCK_BYTES.toLong()).toInt())
                if (startsWithArray(input, block)) return@use
                return readTail(input, length, block)
            }
        } catch (_: java.io.IOException) {
            return null
        }
        // Close the reader before the existing legacy migration replaces the file.
        loadMessages(groupId).lastOrNull()
    }

    override fun appendMessage(groupId: String, message: GroupMessage) = synchronized(lock) {
        if (!safeId(groupId)) return
        val cached = loadMessages(groupId)
        cached.add(message)
        if (cached.size > MAX_MESSAGES + TRIM_HEADROOM) {
            val kept = cached.subList(cached.size - MAX_MESSAGES, cached.size).toList()
            cached.clear()
            cached.addAll(kept)
            writeLines(messagesFile(groupId), cached)
        } else {
            appendLine(messagesFile(groupId), AgentGroupCodec.encodeMessageLine(message))
        }
        Unit
    }

    override fun replaceMessages(groupId: String, messages: List<GroupMessage>) = synchronized(lock) {
        if (!safeId(groupId)) return
        val bounded = if (messages.size > MAX_MESSAGES) messages.takeLast(MAX_MESSAGES) else messages
        val cached = messageCache.getOrPut(groupId) { ArrayList(bounded.size) }
        cached.clear()
        cached.addAll(bounded)
        writeLines(messagesFile(groupId), bounded)
        Unit
    }

    /** Must be called while holding [lock]. */
    private fun loadMessages(groupId: String): MutableList<GroupMessage> {
        messageCache[groupId]?.let { return it }
        val file = messagesFile(groupId)
        val list = ArrayList<GroupMessage>()
        val raw = readText(file)
        if (raw != null && raw.isNotBlank()) {
            if (raw.trimStart().startsWith("[")) {
                // Legacy single JSON array format.
                val decoded = AgentGroupCodec.decodeMessages(raw)
                if (decoded == null) {
                    val backup = File(dir, file.name + ".corrupt")
                    if (backup.exists()) backup.delete()
                    file.renameTo(backup)
                } else {
                    list.addAll(if (decoded.size > MAX_MESSAGES) decoded.takeLast(MAX_MESSAGES) else decoded)
                    // Rewrite in the append-only format so future appends stay O(1).
                    writeLines(file, list)
                }
            } else {
                for (line in raw.lineSequence()) {
                    if (line.isBlank()) continue
                    AgentGroupCodec.decodeMessageLine(line)?.let { list.add(it) }
                }
                if (list.size > MAX_MESSAGES + TRIM_HEADROOM) {
                    val kept = list.subList(list.size - MAX_MESSAGES, list.size).toList()
                    list.clear()
                    list.addAll(kept)
                    writeLines(file, list)
                }
            }
        }
        messageCache[groupId] = list
        return list
    }

    /** Check the first non-whitespace JSON byte, never a fragment of the last line. */
    private fun startsWithArray(input: RandomAccessFile, block: ByteArray): Boolean {
        while (true) {
            val count = input.read(block, 0, minOf(block.size, 256))
            if (count <= 0) return false
            for (i in 0 until count) {
                when (block[i].toInt()) {
                    ' '.code, '\t'.code, '\r'.code, '\n'.code -> continue
                    else -> return block[i].toInt() == '['.code
                }
            }
        }
    }

    /** Scan byte separators, not decoded chunks: a block may split a UTF-8 character. */
    private fun readTail(input: RandomAccessFile, length: Long, block: ByteArray): GroupMessage? {
        var position = length
        var lineEnd = length // EOF also terminates a line without a final newline.
        while (position > 0L) {
            val count = minOf(position, block.size.toLong()).toInt()
            position -= count
            input.seek(position)
            input.readFully(block, 0, count)
            // At the start of the file, treat index -1 as a virtual delimiter.
            val first = if (position == 0L) -1 else 0
            for (i in count - 1 downTo first) {
                if (i >= 0 && block[i] != '\n'.code.toByte() && block[i] != '\r'.code.toByte()) continue
                val start = position + i + 1
                val size = lineEnd - start
                lineEnd = position + i
                if (size <= 0L || size > MAX_PREVIEW_LINE_BYTES) continue
                val message = if (i + 1 + size <= count) {
                    decodePreview(block, i + 1, size.toInt())
                } else {
                    // Only re-read a spanning line once both boundaries and its size are known.
                    val line = ByteArray(size.toInt())
                    input.seek(start)
                    input.readFully(line)
                    decodePreview(line, 0, line.size)
                }
                if (message != null) return message
            }
        }
        return null
    }

    private fun decodePreview(bytes: ByteArray, offset: Int, size: Int): GroupMessage? {
        val line = try {
            bytes.decodeToString(offset, offset + size, throwOnInvalidSequence = true).trim()
        } catch (_: CharacterCodingException) {
            return null
        }
        if (!line.startsWith('{') || !line.endsWith('}')) return null
        return AgentGroupCodec.decodeMessageLine(line)
    }

    private fun appendLine(file: File, line: String) {
        if (!dir.exists()) dir.mkdirs()
        FileOutputStream(file, true).use { out ->
            if (file.length() > 0L) {
                // A previous process kill may have left a partial final line; separate it
                // so it decodes as one skipped corrupt line instead of swallowing this one.
                val last = java.io.RandomAccessFile(file, "r").use { raf ->
                    raf.seek(file.length() - 1)
                    raf.read()
                }
                if (last != '\n'.code) out.write('\n'.code)
            }
            out.write(line.toByteArray(Charsets.UTF_8))
            out.write('\n'.code)
        }
    }

    companion object {
        const val MAX_MESSAGES = 2000
        private const val TAIL_BLOCK_BYTES = 64 * 1024

        // Up to six JSON bytes per UTF-16 unit (72,000 for MESSAGE_MAX), plus metadata.
        // Skip oversized physical lines without accumulating a potentially unbounded bad tail.
        private const val MAX_PREVIEW_LINE_BYTES = 256 * 1024

        /** Extra lines kept before triggering an amortized compaction rewrite. */
        const val TRIM_HEADROOM = 200
    }
}
