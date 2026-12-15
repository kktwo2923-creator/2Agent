package com.openminis.app.ui.chat

import org.junit.Assert.*
import org.junit.Test

class ReplyTailTest {
    @Test fun stopBeforeFirstMainPublication() {
        val tail = ReplyTail()
        val frame = StreamingDelta("新", listOf(AssistantBlock("b", "text", "新")), false)
        tail.seed(frame)
        assertSame(frame, tail.take(null, close = true))
        assertNull(tail.take(frame))
        assertFalse(tail.append("b", "迟"))
    }

    @Test fun pauseThenStopDoesNotDuplicateOrReorder() {
        val text = AssistantBlock("txt", "text", "甲")
        val tool = AssistantBlock("call", "tool_use", toolStatus = ToolBlockStatus.PENDING)
        val frame = StreamingDelta("旧甲", listOf(text, tool), false)
        val tail = ReplyTail()
        assertTrue(tail.append("txt", "乙"))
        assertFalse(tail.append("txt", "😀"))
        val tick = tail.take(frame)!!
        assertEquals("旧甲乙😀", tick.content)
        assertNull(tail.take(tick))
        tail.append("txt", "末")
        val stopped = tail.take(tick, close = true)!!
        assertEquals("旧甲乙😀末", stopped.content)
        assertEquals("甲乙😀末", stopped.toolBlocks.first().content)
        assertSame(tool, stopped.toolBlocks.last())
        assertFalse(tail.append("txt", "迟"))
        assertNull(tail.take(stopped))
    }
    @Test fun retryAndOrderedTextUseOnlyMatchingBlock() {
        val frame = StreamingDelta("ab", listOf(AssistantBlock("a", "text", "a"),
            AssistantBlock("tool", "tool_use"), AssistantBlock("b", "text", "b")), false)
        val tail = ReplyTail()
        tail.append("removed", "old")
        assertNull(tail.take(frame))
        tail.reset()
        tail.append("b", "c")
        val final = tail.take(frame)!!
        assertEquals(listOf("a", "", "bc"), final.toolBlocks.map { it.content })
        assertEquals("abc", final.content)
    }
}
