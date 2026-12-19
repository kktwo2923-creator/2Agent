package com.openminis.app.agent.groups

/**
 * Storage boundary for Agent Groups. The file-backed implementation lives beside
 * this interface; tests use an in-memory store so orchestration can be verified
 * without touching disk.
 *
 * Implementations may be called from a background dispatcher; callers must not
 * assume main-thread access. Every method throws nothing for corrupt on-disk
 * data: it is skipped or treated as empty instead of aborting a screen.
 */
interface AgentGroupStore {
    /** Groups ordered most-recently-updated first. */
    fun groups(): List<AgentGroup>

    fun group(id: String): AgentGroup?

    fun save(group: AgentGroup)

    /** Removes the group and its transcript. */
    fun delete(id: String)

    /** Serialize read/modify/write on a room. Never hold this lock over a network call. */
    fun updateExisting(id: String, change: (AgentGroup) -> AgentGroup): AgentGroup? = synchronized(this) {
        group(id)?.let { before ->
            val after = change(before)
            require(after.id == id)
            if (after != before) save(after)
            after
        }
    }

    fun messages(groupId: String): List<GroupMessage>

    /**
     * Latest message of a room without materializing its whole transcript, for list
     * previews. The default implementation is correct but O(n); file-backed stores
     * override it with a tail read.
     */
    fun lastMessage(groupId: String): GroupMessage? = messages(groupId).lastOrNull()

    fun appendMessage(groupId: String, message: GroupMessage)

    fun replaceMessages(groupId: String, messages: List<GroupMessage>)
}
