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
