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

    fun messages(groupId: String): List<GroupMessage>

    fun appendMessage(groupId: String, message: GroupMessage)

    fun replaceMessages(groupId: String, messages: List<GroupMessage>)
}
