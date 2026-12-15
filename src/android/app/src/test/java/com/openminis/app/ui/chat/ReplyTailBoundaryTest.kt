package com.openminis.app.ui.chat

import org.junit.Assert.*
import org.junit.Test

/** The two interleavings from review58/TailTrace, with the expected (fixed) outcome. */
class ReplyTailBoundaryTest {
    private fun text(id: String, s: String) = AssistantBlock(id, "text", s)
    private fun stopped(d: StreamingDelta, from: Int) =
        InterruptedTurnText.uncommitted(d.content, d.toolBlocks, from)

    @Test fun timerThenFailureThenStopKeepsTheLastCharacter() {
        val blocks = mutableListOf(text("b", "甲"))
        val base = StreamingDelta("甲", blocks.toList(), false)
        val tail = ReplyTail()
        assertFalse(ChatPacing.ready(2, "乙", 10, 1, false))
        assertTrue(tail.append("b", "乙"))
        val painted = tail.take(base)!!
        assertEquals("甲乙", stopped(painted, 0))
        assertEquals("甲", blocks.single().content) // Timer only changed the overlay.
        val full = StringBuilder("甲乙")
        val failed = sealFailedReply("", full.toString(), blocks, 0, 0, full)
        val awaiting = failed.copy(isAwaitingModelResponse = true)
        assertEquals("甲乙", blocks.single().content)
        blocks.clear()
        full.clear()
        assertEquals("甲乙", awaiting.content)
        assertEquals("甲乙", awaiting.toolBlocks.single().content)
        assertEquals("甲乙", stopped(awaiting, 0))
        assertEquals("甲乙", stopped(failed, 0)) // terminal failure, no retry
    }

    @Test fun failedOrderedRunPreservesEarlierTurnAndDoesNotReissueTools() {
        val done = AssistantBlock("ok", "tool_use", toolStatus = ToolBlockStatus.SUCCESS)
        val reasoning = AssistantBlock("r", "thinking", "推理")
        val pending = AssistantBlock("bad", "tool_use", toolStatus = ToolBlockStatus.PENDING)
        val blocks = mutableListOf(text("old", "旧"), done, reasoning, text("a", "甲"), pending, text("b", "乙"))
        val d = sealFailedReply("旧", "甲乙丙", blocks, 2, blocks.lastIndex, StringBuilder("乙丙"))
        assertEquals("旧甲乙丙", d.content)
        assertEquals(listOf("old", "ok", "r", "a", "b"), d.toolBlocks.map { it.id })
        assertSame(done, d.toolBlocks[1])
        assertSame(reasoning, d.toolBlocks[2])
        assertEquals("甲\n乙丙", stopped(d, 2))
        assertEquals(d.toolBlocks, blocks)
        discardAttemptBlocks(blocks, 2)
        assertEquals(listOf("old", "ok"), blocks.map { it.id })
        blocks.add(text("a", "新"))
        assertEquals("新", InterruptedTurnText.uncommitted("旧新", blocks, 2))
        assertEquals("甲\n乙丙", stopped(d, 2))
    }

    @Test fun monolithicTargetBeforeToolAndFallbackNotice() {
        val blocks = mutableListOf(text("x", "甲"), AssistantBlock("t", "tool_use", toolStatus = ToolBlockStatus.STREAMING))
        val failed = sealFailedReply("", "甲乙", blocks, 0, 0, StringBuilder("甲乙"))
        val start = FallbackNoticeBlocks.put(blocks, 0, AssistantBlock("n", "info"))
        assertEquals("甲乙", stopped(failed, 0))
        assertEquals("甲乙", InterruptedTurnText.uncommitted("甲乙", blocks, start))
        discardAttemptBlocks(blocks, start)
        assertEquals(listOf("n"), blocks.map { it.id })
        assertEquals("", InterruptedTurnText.uncommitted("", blocks, start))
    }

    @Test fun everyCrossTierAppendClaimsANewWakeBeforeOldJobExits() {
        for (n in listOf(500, 2000, 8000, 16000, 32000, 64000, 128000, 256000)) {
            val s = "a".repeat(n - 2)
            val tail = ReplyTail()
            assertTrue(tail.append("b", "X"))
            val painted = tail.take(StreamingDelta(s, listOf(text("b", s)), false))!!
            val elapsed = ChatPacing.interval(n - 1)
            assertFalse(ChatPacing.ready(n, "Y", elapsed, 2, false))
            // The previous coroutine is still publishing; the atomic empty -> nonempty
            // transition, not its Job status, owns the next wake.
            assertTrue(tail.append("b", "Y"))
            assertFalse(tail.append("b", "Z"))
            val end = tail.take(painted)!!
            assertEquals(s + "XYZ", end.content)
            assertEquals(end.content, stopped(end, 0))
            assertNull(tail.take(end, close = true))
            assertFalse(tail.append("b", "迟"))
        }
    }
}
