package com.openminis.app.agent.groups

import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

/**
 * Deterministic fuzz over the engine's state machine: every routing mode, every
 * hand-off limit, and replies that mention members / everyone / nobody / nothing.
 * Asserts the queue never loses or duplicates a seat and never exceeds the
 * hand-off budget.
 */
class AgentGroupRoutingInvariantTest {
    private val roster = linkedMapOf(
        "a" to "架构师",
        "b" to "主持",
        "c" to "Reviewer",
        "d" to "测试员",
    )
    private val members = listOf(
        GroupMember("a", "评审"),
        GroupMember("b", "主持"),
        GroupMember("c", "审查"),
        GroupMember("d", "测试"),
    )
    private val texts = listOf(
        "进度", "@a 继续", "@c 看下", "@everyone 表态", "@a @c @d 都看看", "@nobody", "",
    )

    @Test fun queueAndHandoffInvariantsHoldAcrossAllModes() {
        val rnd = Random(7)
        val ids = members.map { it.agentId }.toSet()
        var steps = 0
        for (mode in GroupRoutingMode.entries) {
            repeat(1500) {
                val limit = rnd.nextInt(0, AgentGroupLimits.MAX_HANDOFFS + 1)
                val group = AgentGroup(
                    name = "fuzz", members = members, routing = mode,
                    leadId = "b", handoffLimit = limit, goal = "g",
                )
                var state = AgentGroupEngine.startTurn(group, roster, texts[rnd.nextInt(texts.size)], "d", "m", 1)
                assertTrue(state.stoppedReason == null)
                assertTrue(state.pending.all { it in ids })
                assertTrue(state.pending.distinct().size == state.pending.size)
                var guard = 0
                while (true) {
                    val speaker = AgentGroupEngine.nextSpeaker(state) ?: break
                    guard++
                    assertTrue("step loop in $mode", guard < 100)
                    assertTrue(speaker in ids)
                    state = AgentGroupEngine.afterReply(
                        group, roster, state, speaker, texts[rnd.nextInt(texts.size)], "d", "m",
                    )
                    if (state.stoppedReason != null) break
                    assertTrue("unknown pending in $mode", state.pending.all { it in ids })
                    assertTrue("duplicate pending in $mode", state.pending.distinct().size == state.pending.size)
                    assertTrue("handoff overflow in $mode", state.handoffs in 0..limit)
                    if (mode == GroupRoutingMode.ROUND_ROBIN || mode == GroupRoutingMode.PANEL) {
                        assertTrue("handoff counted in $mode", state.handoffs == 0)
                    }
                    steps++
                }
                assertTrue(
                    "unfinished queue in $mode: ${state.pending}",
                    state.stoppedReason != null || state.pending.isEmpty(),
                )
            }
        }
        assertTrue("fuzz did not exercise the loops", steps > 1000)
    }
}
