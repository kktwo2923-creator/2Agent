package com.openminis.app.ui.chat

/** Only unpainted deltas. Their base is the latest paced text snapshot.
 * No mutable collector-owned list or StringBuilder escapes to Main. */
internal class ReplyTail {
    private val suffix = StringBuilder()
    private var blockId = ""
    private var closed = false
    private var seed: StreamingDelta? = null

    @Synchronized fun seed(frame: StreamingDelta) {
        if (!closed) seed = frame
    }

    @Synchronized fun append(id: String, text: String): Boolean {
        if (closed || text.isEmpty()) return false
        val first = suffix.isEmpty()
        if (first) blockId = id
        check(id == blockId)
        suffix.append(text)
        return first
    }

    @Synchronized fun reset() { suffix.setLength(0); seed = null }

    @Synchronized fun take(base: StreamingDelta?, close: Boolean = false): StreamingDelta? {
        if (close) closed = true
        seed?.let { reset(); return it }
        if (base == null || suffix.isEmpty()) return null
        val idx = base.toolBlocks.indexOfLast { it.kind == "text" && it.id == blockId }
        if (idx < 0) return null
        val blocks = base.toolBlocks.toMutableList()
        val content = base.content + suffix
        val block = blocks[idx]
        blocks[idx] = block.copy(content = if (base.content === block.content) content else block.content + suffix)
        reset()
        return base.copy(content = content, toolBlocks = blocks)
    }
}

/** Seal from the collector, not the timer's suffix (it may already have been consumed).
 * Only the open block needs repair. A failed stream never dispatches its proposed tools;
 * leaving them PENDING would send Stop down the tool-result path instead of saving text.
 * The committed prefix, including completed calls, is never edited. */
internal fun sealFailedReply(
    committed: String, turn: String, blocks: MutableList<AssistantBlock>, start: Int,
    active: Int, run: StringBuilder?,
): StreamingDelta {
    if (run != null && active in start until blocks.size && blocks[active].kind == "text") {
        val text = if (run.length == turn.length) turn else run.toString()
        blocks[active] = blocks[active].copy(content = text)
    }
    for (i in blocks.lastIndex downTo start) {
        if (blocks[i].kind == "tool_use") blocks.removeAt(i)
    }
    return StreamingDelta(if (committed.isEmpty()) turn else committed + turn, blocks.toList(), false)
}

internal fun discardAttemptBlocks(blocks: MutableList<AssistantBlock>, start: Int) {
    while (blocks.size > start) blocks.removeAt(blocks.lastIndex)
}
