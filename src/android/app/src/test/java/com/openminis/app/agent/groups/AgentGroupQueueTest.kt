package com.openminis.app.agent.groups

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentGroupQueueTest {
    @Test fun queueIsFifoAndTrimsText() {
        val q = GroupMessageQueue(limit = 3)
        assertTrue(q.isEmpty)
        assertTrue(q.enqueue("  第一条  "))
        assertTrue(q.enqueue("第二条"))
        assertEquals(listOf("第一条", "第二条"), q.snapshot())
        assertEquals("第一条", q.poll())
        assertEquals("第二条", q.poll())
        assertNull(q.poll())
        assertTrue(q.isEmpty)
    }

    @Test fun blankMessagesAreIgnoredAndFullQueueRefuses() {
        val q = GroupMessageQueue(limit = 2)
        assertFalse(q.enqueue("   "))
        assertFalse(q.enqueue("\n"))
        assertTrue(q.enqueue("a"))
        assertTrue(q.enqueue("b"))
        assertFalse(q.enqueue("c"))
        assertEquals(listOf("a", "b"), q.snapshot())
        assertEquals(2, q.size)
    }

    @Test fun snapshotIsAStableCopyAndOversizeTextIsClipped() {
        val q = GroupMessageQueue(limit = 2)
        val long = "字".repeat(AgentGroupLimits.MESSAGE_MAX + 50)
        assertTrue(q.enqueue(long))
        val snap = q.snapshot()
        q.clear()
        assertTrue(q.isEmpty)
        assertEquals(1, snap.size)
        assertEquals(AgentGroupLimits.MESSAGE_MAX, snap.first().length)
    }

    @Test fun defaultQueueMatchesTheLimitConstant() {
        val q = GroupMessageQueue()
        repeat(AgentGroupLimits.QUEUE_MAX) { assertTrue(q.enqueue("m$it")) }
        assertFalse(q.enqueue("overflow"))
        assertEquals(AgentGroupLimits.QUEUE_MAX, q.size)
    }
}
