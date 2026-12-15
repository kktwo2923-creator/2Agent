package com.openminis.app.data.repository

import kotlin.random.Random
import org.junit.Assert.*
import org.junit.Test

class StablePromptTest {
    @Test fun previewKeepsEveryLineBeforeTheCap() {
        val rng = Random(58)
        for (n in listOf(1, 2, 3, 5, 9)) repeat(40) {
            val s = buildString { repeat(rng.nextInt(45)) { append(listOf("字", "\r", "\n", "\r\n", "\n\n", "😀").random(rng)) } }
            val lines = s.lines()
            val expected = lines.take(n).joinToString("\n")
            val actual = StablePrompt.preview(s, n)
            assertTrue(actual.startsWith(expected))
            if (lines.size > n) {
                assertEquals(expected + "\n... (${lines.size - n} more lines, use memory_get to search)", actual)
            } else {
                assertEquals(expected, actual)
            }
        }
    }

    @Test fun previousDaysPrefixStableWhenTodayGrows() {
        val old = "Yesterday"
        val a = StablePrompt.dailyBody(listOf("Today one", old))
        val b = StablePrompt.dailyBody(listOf("Today two", old))
        assertNotEquals(a, b)
        assertEquals("Yesterday\n\nToday one", a)
        assertEquals("Yesterday\n\nToday two", b)
        assertTrue(b.startsWith("Yesterday\n\n"))
    }

    @Test fun cacheKeyCoversEveryVisibleField() {
        val c = SkillRowCache { id, name, description, triggers -> "$id|$name|$description|$triggers" }
        val a = c.row("s", "A", "one", listOf("x"))
        assertEquals("s|A|one|x", a)
        assertSame("same fields must reuse the rendered row", a, c.row("s", "A", "one", listOf("x")))
        assertNotEquals(a, c.row("s", "A", "two", listOf("x")))
        assertNotEquals(a, c.row("s", "B", "one", listOf("x")))
        assertNotEquals(a, c.row("s2", "A", "one", listOf("x")))
        assertNotEquals(a, c.row("s", "A", "one", listOf("y")))
        // The cached text is the trigger text the model sees, not the raw list.
        assertEquals("s|A|one|invoice, 发票", c.row("s", "A", "one", listOf("invoice", "发票")))
    }

    @Test fun oversizedFieldsBypassTheCacheButStayCorrect() {
        val c = SkillRowCache { id, _, description, _ -> "$id:${description.length}" }
        val huge = "长".repeat(5000)
        assertEquals("s:5000", c.row("s", "A", huge, emptyList()))
        assertEquals("s:5000", c.row("s", "A", huge, emptyList()))
        val wide = (1..40).map { "t$it" }
        assertTrue(c.row("s", "A", "d", wide).startsWith("s:1"))
    }

    @Test fun selectionOrderIsDeterministic() {
        val items = listOf("z", "b", "a", "c")
        val once = StablePrompt.selected(items) { it }
        assertEquals(listOf("a", "b", "c", "z"), once)
        assertEquals(once, StablePrompt.selected(items.reversed()) { it })
    }
}
