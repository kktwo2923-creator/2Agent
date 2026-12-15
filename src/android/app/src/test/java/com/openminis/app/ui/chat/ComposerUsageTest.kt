package com.openminis.app.ui.chat

import org.junit.Assert.*
import org.junit.Test

class ComposerUsageTest {
    @Test fun sampleAndUnits() {
        assertEquals("118.5K", MeterText.tokens(118_500))
        assertEquals("999", MeterText.tokens(999))
        assertEquals("1K", MeterText.tokens(1_000))
        assertEquals("1M", MeterText.tokens(999_999))
        assertEquals("1.2M", MeterText.tokens(1_200_000))
        assertEquals("2.3B", MeterText.tokens(2_300_000_000))
        assertEquals("91.7", MeterText.speed(91.72))
        assertEquals("77%", MeterText.percent(76.89))
        assertEquals("13%", MeterText.percent(12.7))
        assertEquals("—", MeterText.percent(null))
        assertEquals("—", MeterText.speed(null))
        assertEquals("0%", MeterText.percent(0.0))
        assertEquals("100%", MeterText.percent(120.0))
    }
    @Test fun unknownAndExplicitZeroStayDifferent() {
        val first = """{"inputTokens":200,"cacheReadTokens":800,"cacheReported":true,"outputTokens":40,"streamMs":1000}"""
        val last = """{"inputTokens":9000,"outputTokens":11,"streamMs":4200,"attemptMs":1000,"cacheReported":false}"""
        val done = MeterUsage.parse(listOf(first,last))
        assertEquals(10051L, done.total)
        assertEquals(80.0, done.hitPercent!!, 0.0)
        assertEquals(11.0, done.lastSpeed!!, 0.0)
        assertNull(done.lastHitPercent)
        val zero = MeterUsage.parse(listOf(last.replace("false", "true")))
        assertEquals(0.0, zero.hitPercent!!, 0.0)
        assertEquals(0.0, zero.lastHitPercent!!, 0.0)
        for (tail in listOf("", "null", "{invalid", "{}")) {
            val stats = MeterUsage.parse(listOf(first,tail))
            assertEquals(1040L, stats.total)
            assertNull(stats.lastHitPercent)
            assertNull(stats.lastSpeed)
        }
        assertNull(MeterUsage.parse(emptyList()).hitPercent)
        assertEquals(1.0, MeterUsage.parse(listOf("""{"cacheReadInputTokens":1,"inputTokens":99}""")).hitPercent!!, 0.0)
    }
    @Test fun countQuestionsAndOnlyToolSteps() {
        val q = ChatMessage("q", "user", "测试")
        val a = ChatMessage("a", "assistant", "", toolBlocks = listOf(
            AssistantBlock("thought","thinking"),AssistantBlock("t","text","hi"),
            AssistantBlock("1","tool_use"),AssistantBlock("2","tool_use",toolStatus=ToolBlockStatus.FAILED)))
        val history=listOf(q,a,q.copy(id="queued",isQueued=true),q.copy(id="system",role="system"))
        val counts=MeterCounts.from(history)
        assertEquals(1,counts.rounds); assertEquals(2,counts.steps)
        val more=mapOf("a" to StreamingDelta("",a.toolBlocks+AssistantBlock("3","tool_use"),false))
        assertEquals(3, counts.withOverlay(more))
        assertEquals(2, counts.withOverlay(emptyMap()))
        assertEquals(0,MeterCounts.from(emptyList()).rounds)
    }
}
