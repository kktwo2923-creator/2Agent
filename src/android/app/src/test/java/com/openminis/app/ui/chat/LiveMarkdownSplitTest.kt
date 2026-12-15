package com.openminis.app.ui.chat

import kotlin.random.Random
import org.junit.Assert.*
import org.junit.Test

class LiveMarkdownSplitTest {
    @Test fun matchesOriginalOnEveryPrefixAndRollback() {
        val random = Random(57)
        val cache = LiveMarkdownSplit()
        repeat(50) {
            val source = buildString {
                repeat(40) { append(listOf("\n", "\r", "\r\n", "\n\n", " ```kt", "```", "`", "文本", "😀", "\t", "\u3000", "| x |", "## H").random(random)) }
            }
            for (i in 0..source.length) {
                val prefix = source.take(i)
                assertEquals(splitMarkdownIntoBlockTexts(prefix), cache.split(prefix))
            }
            for (replacement in listOf(source.reversed(), "正文\n\n" + source, source.take(20))) {
                assertEquals(splitMarkdownIntoBlockTexts(replacement), cache.split(replacement))
            }
        }
    }

    @Test fun reusesRowsAndBoundsResplitForLongProse() {
        val cache = LiveMarkdownSplit()
        val prefix = ("段".repeat(98) + "\n\n").repeat(640)
        val first = cache.split(prefix)
        var oldChars = 0L
        var newChars = 0L
        repeat(100) { n ->
            val input = prefix + "后".repeat(n + 1)
            val rows = cache.split(input)
            oldChars += input.length
            newChars += cache.lastSplitChars
            assertSame(first.first(), rows.first())
            assertEquals(splitMarkdownIntoBlockTexts(input), rows)
            assertSame(rows, cache.split(input))
        }
        assertEquals(6_405_050L, oldChars)
        assertEquals(5_050L, newChars)
        println("split UTF16 units excluding prefix comparison: $oldChars -> $newChars")
    }

    @Test fun longBubbleRefreshBudget() {
        val old = listOf(240L, 320L, 600L, 1000L, 1500L)
        val sizes = listOf(8000, 16000, 32000, 64000, 128000)
        val current = sizes.map { ChatPacing.interval(it) }
        assertEquals(listOf(160L, 200L, 240L, 320L, 480L), current)
        sizes.forEachIndexed { i, n ->
            assertTrue(current[i] < old[i])
            assertTrue(ChatPacing.ready(n, "字", 0L, 1, true))
            assertFalse(ChatPacing.ready(n, "字", current[i]-1, 1, false))
            assertTrue(ChatPacing.ready(n, "字", current[i], 1, false))
        }
    }
}
