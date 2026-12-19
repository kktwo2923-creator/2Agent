package com.openminis.app.agent.groups

/**
 * Bounded FIFO of follow-up messages typed while a round is still running —
 * the Mira-style "the next message waits in the queue while the agent finishes
 * its turn" behaviour. A queued message becomes the next user turn as soon as
 * the current one completes, so nothing a person sends is dropped.
 *
 * Pure Kotlin so the queue order, cap and blank handling are unit tested without
 * an Android runtime.
 */
class GroupMessageQueue(private val limit: Int = AgentGroupLimits.QUEUE_MAX) {
    private val items = ArrayDeque<String>()

    val size: Int get() = items.size

    val isEmpty: Boolean get() = items.isEmpty()

    /** Trimmed copy of the pending texts, oldest first. */
    fun snapshot(): List<String> = items.toList()

    /**
     * Appends [text] after trimming. Blank text is ignored and a full queue is
     * refused rather than growing without bound; returns true only when queued.
     */
    fun enqueue(text: String): Boolean {
        val clean = text.trim()
        if (clean.isEmpty() || items.size >= limit) return false
        items.addLast(clean.take(AgentGroupLimits.MESSAGE_MAX))
        return true
    }

    /** Removes and returns the oldest pending message, or null when empty. */
    fun poll(): String? = if (items.isEmpty()) null else items.removeFirst()

    fun clear() = items.clear()
}
