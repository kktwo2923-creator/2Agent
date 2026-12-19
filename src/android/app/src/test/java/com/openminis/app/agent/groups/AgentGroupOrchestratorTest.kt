package com.openminis.app.agent.groups

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentGroupOrchestratorTest {
    private class MemoryStore : AgentGroupStore {
        val groupsById = LinkedHashMap<String, AgentGroup>()
        private val messagesById = HashMap<String, MutableList<GroupMessage>>()

        override fun groups(): List<AgentGroup> = groupsById.values.sortedByDescending { it.updatedAt }
        override fun group(id: String): AgentGroup? = groupsById[id]
        override fun save(group: AgentGroup) { groupsById[group.id] = group }
        override fun delete(id: String) {
            groupsById.remove(id)
            messagesById.remove(id)
        }
        override fun messages(groupId: String): List<GroupMessage> = messagesById[groupId]?.toList() ?: emptyList()
        override fun appendMessage(groupId: String, message: GroupMessage) {
            messagesById.getOrPut(groupId) { ArrayList() }.add(message)
        }
        override fun replaceMessages(groupId: String, messages: List<GroupMessage>) {
            messagesById[groupId] = messages.toMutableList()
        }
    }

    private val roster = linkedMapOf(
        "a" to "架构师",
        "b" to "General Sub Agent",
        "c" to "Reviewer",
    )

    private fun newGroup(
        routing: GroupRoutingMode = GroupRoutingMode.MENTION,
        leadId: String? = "b",
        handoffLimit: Int = 2,
        budget: GroupBudget = GroupBudget(),
        status: GroupStatus = GroupStatus.ACTIVE,
    ): AgentGroup = AgentGroup(
        id = "g1",
        name = "发布评审群",
        goal = "确认可发布",
        memo = "简洁回答",
        routing = routing,
        leadId = leadId,
        members = listOf(
            GroupMember("a", "架构评审"),
            GroupMember("b", "主持与收口"),
            GroupMember("c", "代码审查"),
        ),
        handoffLimit = handoffLimit,
        status = status,
        budget = budget,
    )

    private fun orchestrator(
        store: AgentGroupStore,
        runner: GroupMemberRunner,
        timeoutMs: Long = 5_000,
    ) = AgentGroupOrchestrator(
        store = store,
        runner = runner,
        callTimeoutMs = timeoutMs,
        now = { 1_000L },
        dayKey = { "2026-12-19" },
        monthKey = { "2026-12" },
    )

    @Test fun mentionTurnRunsLeadThenMentionedMemberAndChargesUsage() = runBlocking {
        val store = MemoryStore().apply { save(newGroup(handoffLimit = 2)) }
        val calls = ArrayList<String>()
        val prompts = HashMap<String, String>()
        val systemPrompts = HashMap<String, String>()
        val runner = GroupMemberRunner { _, speakerId, _, _, systemPrompt, prompt, onDelta ->
            calls += speakerId
            prompts[speakerId] = prompt
            systemPrompts[speakerId] = systemPrompt
            if (speakerId == "b") {
                onDelta("先看架构，")
                onDelta("@Reviewer 也看一下")
                GroupMemberReply(
                    text = "先看架构，@Reviewer 也看一下",
                    costUsd = 0.02,
                    tokens = 100,
                    modelLabel = "fake-lead",
                )
            } else {
                onDelta("回归通过")
                GroupMemberReply(
                    text = "回归通过",
                    costUsd = 0.01,
                    tokens = 50,
                    modelLabel = "fake-reviewer",
                )
            }
        }
        val events = ArrayList<GroupTurnEvent>()
        val result = orchestrator(store, runner).sendUserMessage("g1", "开始评审", roster) { events += it }!!
        assertNull(result.stoppedReason)
        assertEquals(listOf("b", "c"), calls)
        assertTrue(systemPrompts.getValue("b").contains("你是 Agent 群组「发布评审群」中的成员「General Sub Agent」"))
        assertTrue(systemPrompts.getValue("b").contains("确认可发布"))
        assertFalse(systemPrompts.getValue("c").contains("先看架构"))
        assertTrue(prompts.getValue("c").contains("先看架构，@Reviewer 也看一下"))

        val messages = result.messages
        assertEquals(3, messages.size)
        assertEquals(GroupMessage.ROLE_USER, messages[0].role)
        assertEquals("开始评审", messages[0].text)
        assertEquals(1, messages[0].round)
        assertEquals(GroupMessage.ROLE_AGENT, messages[1].role)
        assertEquals("b", messages[1].speakerId)
        assertEquals(listOf("c"), messages[1].mentions)
        assertEquals(100, messages[1].tokens)
        assertEquals("fake-lead", messages[1].modelLabel)
        assertEquals("c", messages[2].speakerId)
        assertEquals("回归通过", messages[2].text)

        val saved = store.group("g1")!!
        assertEquals(150L, saved.spentTotalTokens)
        assertEquals(0.03, saved.spentTotalUsd, 1e-9)
        assertEquals(0.03, saved.spentTodayUsd, 1e-9)
        assertEquals(2, events.count { it is GroupTurnEvent.SpeakerStarted })
        assertEquals(
            listOf("先看架构，", "@Reviewer 也看一下"),
            events.filterIsInstance<GroupTurnEvent.SpeakerDelta>()
                .filter { it.speakerId == "b" }
                .map { it.delta },
        )
        assertTrue(events.any { it is GroupTurnEvent.MessageAdded && it.message.role == GroupMessage.ROLE_USER })

        // Next user message gets a new round number and starts from the lead again.
        val second = orchestrator(store, GroupMemberRunner { _, speakerId, _, _, _, _, _ ->
            GroupMemberReply(text = "收到 $speakerId", tokens = 10)
        }).sendUserMessage("g1", "继续", roster)!!
        assertEquals(2, second.messages.last { it.role == GroupMessage.ROLE_USER }.round)
        assertEquals(2, second.messages.last { it.role == GroupMessage.ROLE_AGENT }.round)
        assertEquals(160L, store.group("g1")!!.spentTotalTokens)
    }

    @Test fun memberModelOverrideReachesTheRunner() = runBlocking {
        val store = MemoryStore().apply {
            save(
                newGroup().copy(
                    members = listOf(
                        GroupMember("a", "架构评审", "🧠", "mg-strong"),
                        GroupMember("b", "主持与收口"),
                        GroupMember("c", "代码审查"),
                    ),
                ),
            )
        }
        val seen = HashMap<String, String?>()
        val result = orchestrator(store, GroupMemberRunner { _, speakerId, _, modelGroupId, _, _, _ ->
            seen[speakerId] = modelGroupId
            GroupMemberReply(text = "完成")
        }).sendUserMessage("g1", "@架构师 请看", roster)!!
        assertNull(result.stoppedReason)
        assertEquals("mg-strong", seen["a"])
        assertNull(seen["b"])
    }

    @Test fun tokenBudgetStopsBeforeTheNextSpeakerAndRecordsNotice() = runBlocking {
        val store = MemoryStore().apply {
            save(newGroup(budget = GroupBudget(totalTokens = 100)))
        }
        val calls = ArrayList<String>()
        val result = orchestrator(store, GroupMemberRunner { _, speakerId, _, _, _, _, _ ->
            calls += speakerId
            GroupMemberReply(text = "@Reviewer 请看", tokens = 100)
        }).sendUserMessage("g1", "@General Sub Agent 开始", roster)!!
        assertEquals(listOf("b"), calls)
        assertNotNull(result.stoppedReason)
        assertTrue(result.stoppedReason!!.contains("token"))
        val last = result.messages.last()
        assertEquals(GroupMessage.ROLE_SYSTEM, last.role)
        assertTrue(last.text.contains("本轮已停止"))
        assertEquals(100L, store.group("g1")!!.spentTotalTokens)
    }

    @Test fun runnerErrorStopsTurnWithoutAgentMessage() = runBlocking {
        val store = MemoryStore().apply { save(newGroup()) }
        val result = orchestrator(store, GroupMemberRunner { _, _, _, _, _, _, _ ->
            throw IllegalStateException("provider down")
        }).sendUserMessage("g1", "开始", roster)!!
        assertNotNull(result.stoppedReason)
        assertTrue(result.stoppedReason!!.contains("provider down"))
        // user message + system notice only
        assertEquals(2, result.messages.size)
        assertEquals(GroupMessage.ROLE_SYSTEM, result.messages[1].role)
        assertEquals(0.0, store.group("g1")!!.spentTotalUsd, 0.0)
    }

    @Test fun slowSpeakerTimesOutAndStops() = runBlocking {
        val store = MemoryStore().apply { save(newGroup()) }
        val started = System.nanoTime()
        val result = orchestrator(
            store,
            GroupMemberRunner { _, _, _, _, _, _, _ ->
                delay(500)
                GroupMemberReply(text = "too late")
            },
            timeoutMs = 30,
        ).sendUserMessage("g1", "开始", roster)!!
        assertTrue((System.nanoTime() - started) < 400_000_000L)
        assertNotNull(result.stoppedReason)
        assertTrue(result.stoppedReason!!.contains("超时"))
        assertEquals(GroupMessage.ROLE_SYSTEM, result.messages.last().role)
    }

    @Test fun blankReplyIsNotStoredButUsageIsCharged() = runBlocking {
        val store = MemoryStore().apply { save(newGroup()) }
        val result = orchestrator(store, GroupMemberRunner { _, _, _, _, _, _, _ ->
            GroupMemberReply(text = "   ", tokens = 42)
        }).sendUserMessage("g1", "开始", roster)!!
        assertNotNull(result.stoppedReason)
        assertTrue(result.stoppedReason!!.contains("没有返回内容"))
        assertEquals(0, result.messages.count { it.role == GroupMessage.ROLE_AGENT })
        assertEquals(42L, store.group("g1")!!.spentTotalTokens)
    }

    @Test fun pausedGroupRecordsNoticeAndDoesNotCallModel() = runBlocking {
        val store = MemoryStore().apply { save(newGroup(status = GroupStatus.PAUSED)) }
        var called = false
        val result = orchestrator(store, GroupMemberRunner { _, _, _, _, _, _, _ ->
            called = true
            GroupMemberReply(text = "x")
        }).sendUserMessage("g1", "开始", roster)!!
        assertFalse(called)
        assertNotNull(result.stoppedReason)
        assertEquals(GroupMessage.ROLE_SYSTEM, result.messages.last().role)
    }

    @Test fun missingGroupAndBlankMessageAreHandled() = runBlocking {
        val store = MemoryStore().apply { save(newGroup()) }
        val orch = orchestrator(store, GroupMemberRunner { _, _, _, _, _, _, _ -> GroupMemberReply(text = "x") })
        assertNull(orch.sendUserMessage("missing", "hi", roster))
        var threw = false
        try {
            orch.sendUserMessage("g1", "   ", roster)
        } catch (e: IllegalArgumentException) {
            threw = true
        }
        assertTrue(threw)
        assertTrue(store.messages("g1").isEmpty())
    }

    @Test fun secondSendWhileBusyIsRejectedWithoutWriting() = runBlocking {
        val store = MemoryStore().apply { save(newGroup()) }
        val started = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<Unit>()
        val orch = orchestrator(store, GroupMemberRunner { _, speakerId, _, _, _, _, _ ->
            if (speakerId == "b") {
                started.complete(Unit)
                gate.await()
            }
            GroupMemberReply(text = "完成")
        })
        val first = async { orch.sendUserMessage("g1", "开始", roster) }
        started.await()
        val busy = orch.sendUserMessage("g1", "插队", roster)!!
        assertTrue(busy.stoppedReason!!.contains("正在回复中"))
        assertEquals(1, busy.messages.size)
        gate.complete(Unit)
        val done = first.await()!!
        assertNull(done.stoppedReason)
        assertEquals(2, store.messages("g1").size)
        assertFalse(orch.isRunning("g1"))
    }

    @Test fun cancellingTheTurnRecordsInterruptionAndClearsRunningState() = runBlocking {
        val store = MemoryStore().apply { save(newGroup()) }
        val entered = CompletableDeferred<Unit>()
        val orch = orchestrator(store, GroupMemberRunner { _, _, _, _, _, _, _ ->
            entered.complete(Unit)
            delay(10_000)
            GroupMemberReply(text = "never")
        })
        val job = launch { orch.sendUserMessage("g1", "开始", roster) }
        entered.await()
        job.cancel()
        job.join()
        assertFalse(orch.isRunning("g1"))
        val messages = store.messages("g1")
        assertEquals(GroupMessage.ROLE_USER, messages.first().role)
        assertEquals(GroupMessage.ROLE_SYSTEM, messages.last().role)
        assertTrue(messages.last().text.contains("中断"))
    }

    @Test fun moderatedRoundLetsLeadOpenThenClosesAfterSpecialist() = runBlocking {
        val store = MemoryStore().apply {
            save(newGroup(routing = GroupRoutingMode.MODERATED, leadId = "b", handoffLimit = 2))
        }
        val calls = ArrayList<String>()
        val result = orchestrator(store, GroupMemberRunner { _, speakerId, _, _, _, _, _ ->
            calls += speakerId
            when (speakerId) {
                "b" -> if (calls.size > 1) GroupMemberReply(text = "结论：可发布") else GroupMemberReply(text = "@Reviewer 请审查")
                else -> GroupMemberReply(text = "审查通过")
            }
        }).sendUserMessage("g1", "请评审", roster)!!
        assertNull(result.stoppedReason)
        assertEquals(listOf("b", "c", "b"), calls)
        assertEquals(3, result.messages.count { it.role == GroupMessage.ROLE_AGENT })
    }
}
