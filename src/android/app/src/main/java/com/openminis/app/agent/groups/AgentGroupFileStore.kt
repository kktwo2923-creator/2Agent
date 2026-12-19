package com.openminis.app.agent.groups

import java.io.File

/**
 * JSON file store for Agent Groups. One metadata file and one transcript file per
 * group live in [dir], named `group-<id>.json` / `messages-<id>.json`.
 *
 * - Writes go through a temp file + atomic rename so a kill mid-write cannot
 *   leave a truncated group file behind.
 * - Ids read from disk must be safe path segments; corrupted or foreign files
 *   are ignored rather than letting a crafted id escape [dir].
 * - Transcripts are capped at [MAX_MESSAGES] (oldest dropped) so one room cannot
 *   grow without bound.
 */
class AgentGroupFileStore(private val dir: File) : AgentGroupStore {
    private val lock = Any()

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
        groupFile(id).delete()
        messagesFile(id).delete()
        Unit
    }

    override fun messages(groupId: String): List<GroupMessage> = synchronized(lock) {
        if (!safeId(groupId)) return emptyList()
        val raw = readText(messagesFile(groupId)) ?: return emptyList()
        AgentGroupCodec.decodeMessages(raw) ?: emptyList()
    }

    override fun appendMessage(groupId: String, message: GroupMessage) = synchronized(lock) {
        if (!safeId(groupId)) return
        val current = messages(groupId)
        val next = ArrayList<GroupMessage>(current.size + 1)
        next.addAll(current)
        next.add(message)
        val bounded = if (next.size > MAX_MESSAGES) next.subList(next.size - MAX_MESSAGES, next.size) else next
        writeAtomic(messagesFile(groupId), AgentGroupCodec.encodeMessages(bounded))
        Unit
    }

    override fun replaceMessages(groupId: String, messages: List<GroupMessage>) = synchronized(lock) {
        if (!safeId(groupId)) return
        val bounded = if (messages.size > MAX_MESSAGES) messages.takeLast(MAX_MESSAGES) else messages
        writeAtomic(messagesFile(groupId), AgentGroupCodec.encodeMessages(bounded))
        Unit
    }

    companion object {
        const val MAX_MESSAGES = 2000
    }
}
