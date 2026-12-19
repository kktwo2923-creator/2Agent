package com.openminis.app.agent.groups

/**
 * Bounded FIFO of follow-up messages typed while a round is still running —
 * the Mira-style "the next message waits in the queue while the agent finishes
 * its turn" behaviour. A queued message becomes the next user turn as soon as
 * the current one completes, so nothing a person sends is dropped.
 *
 * The queue is touched from the main thread (send / clear) and from the turn
 * coroutine on Dispatchers.IO (poll after a round), so every method is guarded
 * by one lock; a bare ArrayDeque would be a data race there.
 *
 * Pure Kotlin so the queue order, cap and blank handling are unit tested without
 * an Android runtime.
 */
class GroupMessageQueue(private val limit: Int = AgentGroupLimits.QUEUE_MAX) {
    private val lock = Any()
    private val items = ArrayDeque<String>()

    val size: Int get() = synchronized(lock) { items.size }

    val isEmpty: Boolean get() = synchronized(lock) { items.isEmpty() }

    /** Trimmed copy of the pending texts, oldest first. */
    fun snapshot(): List<String> = synchronized(lock) { items.toList() }

    /**
     * Appends [text] after trimming. Blank text is ignored and a full queue is
     * refused rather than growing without bound; returns true only when queued.
     */
    fun enqueue(text: String): Boolean = synchronized(lock) {
        val clean = text.trim()
        if (clean.isEmpty() || items.size >= limit) return@synchronized false
        items.addLast(clean.take(AgentGroupLimits.MESSAGE_MAX))
        true
    }

    /** Removes and returns the oldest pending message, or null when empty. */
    fun poll(): String? = synchronized(lock) {
        if (items.isEmpty()) null else items.removeFirst()
    }

    fun clear() = synchronized(lock) { items.clear() }
}
