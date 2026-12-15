package com.openminis.app.ui.chat

import kotlin.random.Random
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test

class ComposerMentionTest {
    @Test fun exactCaretAndBoundaries() {
        for (size in listOf(0, 1, 47, 48, 49, 95, 96, 97, 32000)) {
            val body = "拼".repeat(size)
            for (prefix in listOf("", "@", "＠", "a@", "@a＠", "🌲\u3000＠", "\t@", "\n@", "@a\u00a0", "@a\u200b")) {
                val t = prefix + body + " ＠尾巴"
                for (caret in listOf(-1, 0, 1, t.length / 2, prefix.length + size, t.length, Int.MAX_VALUE)) {
                    assertEquals(referenceAnchor(t, caret), ComposerMention.anchor(t, caret))
                }
            }
        }
    }

    @Test fun continuousTypingReplacementsAndSelectionMoves() {
        val rng = Random(57)
        var text = "@开头 " + "草稿".repeat(1000)
        repeat(4000) {
            val caret = if (it % 4 == 0) rng.nextInt(text.length + 1) else text.length
            val inserted = listOf("中", "@", "＠", "\u3000", "\n", "", "拼音".repeat(30), "🌲").random(rng)
            text = text.replaceRange(caret, minOf(text.length, caret + rng.nextInt(32)), inserted)
            val end = caret + inserted.length
            assertEquals(referenceAnchor(text, end), ComposerMention.anchor(text, end))
        }
    }

    @Test fun staleMenuNeverReplacesAnExternalEditOrCrashesAtEnd() {
        for (draft in listOf("", "正文", "正文 ", "正文 新稿", "正文 @错词", "正文x@旧词")) {
            val caret = draft.length
            assertEquals(draft to caret, ComposerMention.commit(draft, caret, 3, "旧词", "/file"))
        }
        assertEquals("@" to 1, ComposerMention.commit("@", 1, -1, "", "/file"))
    }

    @Test fun replaceWholeActiveTokenWithoutRewritingSurroundingDraft() {
        val before = "🌲前文\n"
        val path = "/文档/🌲.txt"
        val expected = "$before@$path "
        for (marker in listOf('@', '＠')) {
            val text = "$before${marker}文档abc\n尾段\n"
            assertEquals("$expected\n尾段\n" to expected.length,
                ComposerMention.commit(text, before.length + 3, before.length, "文档", path))
        }
        assertEquals("@/x " to 4, ComposerMention.commit("@", 1, 0, "", "/x"))
    }

    @Test fun sameFilterReusedButDifferentSameLengthEditIsVisible() {
        val previous = "候选".repeat(2000)
        val t = "abc ＠$previous 尾"
        assertSame(previous, ComposerMention.filter(t, 5, 5 + previous.length, previous))
        assertEquals("新词", ComposerMention.filter("@新词", 1, 3, "旧词"))
        assertEquals("", ComposerMention.filter("@", 1, 1, "旧词"))
    }
}

/** v57's exact nearest-marker and whitespace rules, kept as an independent reference. */
private fun referenceAnchor(text: String, caret: Int): Int {
    var i = caret.coerceIn(0, text.length)
    while (i > 0) {
        val prev = i - 1
        val c = text[prev]
        if (c.isWhitespace()) break
        if (c == '@' || c == '＠') {
            return if (prev == 0 || text[prev - 1].isWhitespace()) prev else -1
        }
        i = prev
    }
    return -1
}
