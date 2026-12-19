package com.openminis.app.agent.groups

import org.junit.Assert.assertEquals
import org.junit.Test
import kotlin.random.Random

/**
 * Differential check for the windowed [AgentGroupEngine.speakerPrompts] transcript:
 * the rewritten tail walker must produce byte-identical output to the original
 * "format every line, then slice" algorithm for every history shape.
 */
class TranscriptWindowEquivalenceTest {
    private val roster = linkedMapOf(
        "a" to "架构师",
        "b" to "主持",
        "c" to "Reviewer",
    )
    private val members = listOf(
        GroupMember("a", "评审"),
        GroupMember("b", "主持"),
        GroupMember("c", "审查"),
    )
    private val group = AgentGroup(name = "校验群", goal = "验证窗口", members = members, handoffLimit = 2)

    private fun referenceTail(messages: List<GroupMessage>, maxChars: Int): String {
        val lines = ArrayList<String>()
        for (message in messages) {
            if (message.role == GroupMessage.ROLE_SYSTEM) continue
            val name = message.speakerName.ifBlank {
                message.speakerId?.let { roster[it] } ?: if (message.role == GroupMessage.ROLE_USER) "用户" else "助手"
            }
            lines.add("$name: ${message.text.trim()}\n")
        }
        if (lines.isEmpty()) return "（暂无历史）"
        var used = 0
        var index = lines.size - 1
        while (index >= 0) {
            val length = lines[index].length
            if (used > 0 && used + length > maxChars) break
            used += length
            index--
        }
        val idealStart = (index + 1).coerceAtMost(lines.size - 1)
        val start = if (idealStart == 0) 0 else {
            val block = ((idealStart + 7) / 8) * 8
            if (block < lines.size) block else idealStart
        }
        val out = StringBuilder()
        for (i in start until lines.size) {
            val line = lines[i]
            if (out.isNotEmpty() && out.length + line.length > maxChars) break
            if (out.isEmpty() && line.length > maxChars) out.append(line.take(maxChars)) else out.append(line)
        }
        return out.toString().trim().ifEmpty { "（暂无历史）" }
    }

    private fun engineTail(messages: List<GroupMessage>, maxChars: Int): String {
        val user = AgentGroupEngine.speakerPrompts(
            group = group,
            roster = roster,
            speakerId = "b",
            state = GroupTurnState(round = 3, pending = listOf("b")),
            transcript = messages,
            maxTranscriptChars = maxChars,
        ).user
        return user.substringAfter("[共同对话（最近内容）]\n").substringBefore("\n\n[本轮]")
    }

    private fun randomMessage(rnd: Random, index: Int): GroupMessage {
        val kind = rnd.nextInt(10)
        return when {
            kind == 0 -> GroupMessage(
                round = index / 4, role = GroupMessage.ROLE_SYSTEM, text = "系统提示 $index ".repeat(rnd.nextInt(1, 30)),
            )
            kind <= 4 -> GroupMessage(
                round = index / 4, role = GroupMessage.ROLE_USER,
                text = "用户说" + "字".repeat(rnd.nextInt(0, 40)) + " line$index\n" + "x".repeat(rnd.nextInt(0, 10)),
            )
            else -> GroupMessage(
                round = index / 4, role = GroupMessage.ROLE_AGENT,
                speakerId = listOf("a", "b", "c")[rnd.nextInt(3)],
                speakerName = listOf("", "架构师", "Reviewer")[rnd.nextInt(3)],
                text = "回复" + "内".repeat(rnd.nextInt(0, 60)) + " " + "w".repeat(rnd.nextInt(0, 20)),
            )
        }
    }

    @Test fun rewrittenTailMatchesTheReferenceForRandomHistories() {
        val rnd = Random(20261220)
        repeat(120) { round ->
            val size = when (round % 4) {
                0 -> rnd.nextInt(0, 6)
                1 -> rnd.nextInt(5, 40)
                2 -> rnd.nextInt(30, 120)
                else -> rnd.nextInt(100, 400)
            }
            val history = (0 until size).map { randomMessage(rnd, it) }
            for (budget in intArrayOf(200, 320, 1200, 12000)) {
                assertEquals(
                    "history=$size budget=$budget",
                    referenceTail(history, budget),
                    engineTail(history, budget),
                )
            }
        }
    }

    @Test fun oversizedSingleLineIsTruncatedToBudget() {
        val huge = GroupMessage(round = 1, role = GroupMessage.ROLE_USER, text = "长".repeat(600))
        val tail = engineTail(listOf(huge), 200)
        assertEquals(referenceTail(listOf(huge), 200), tail)
        assertEquals(200, tail.length)
    }

    @Test fun systemOnlyHistoryRendersThePlaceholder() {
        val onlySystem = listOf(GroupMessage(round = 1, role = GroupMessage.ROLE_SYSTEM, text = "通知"))
        assertEquals("（暂无历史）", engineTail(onlySystem, 1200))
        assertEquals("（暂无历史）", referenceTail(onlySystem, 1200))
    }
}
