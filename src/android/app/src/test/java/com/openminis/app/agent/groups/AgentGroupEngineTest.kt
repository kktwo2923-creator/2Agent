package com.openminis.app.agent.groups

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentGroupEngineTest {
    private val roster = linkedMapOf(
        "a" to "架构师",
        "b" to "General Sub Agent",
        "c" to "Reviewer",
        "d" to "测试员",
    )
    private val members = listOf(
        GroupMember("a", "架构评审"),
        GroupMember("b", "主持与收口"),
        GroupMember("c", "代码审查"),
    )

    private fun group(
        routing: GroupRoutingMode = GroupRoutingMode.MENTION,
        leadId: String? = "b",
        handoffLimit: Int = AgentGroupLimits.DEFAULT_HANDOFFS,
        budget: GroupBudget = GroupBudget(),
        status: GroupStatus = GroupStatus.ACTIVE,
    ) = AgentGroup(
        name = "发布评审群",
        goal = "确认 1.16.13 可发布",
        memo = "回答控制在 200 字内",
        routing = routing,
        leadId = leadId,
        members = members,
        handoffLimit = handoffLimit,
        status = status,
        budget = budget,
    )

    @Test fun mentionsMatchLongestRosterNamesAndSkipEmailAddresses() {
        val match = AgentGroupEngine.parseMentions(
            "请 @架构师 和 @general sub agent，抄送 @Reviewer！@unknown 邮箱 dev@Reviewer",
            members, roster,
        )
        assertEquals(listOf("a", "b", "c"), match.memberIds)
        assertEquals(listOf("unknown"), match.unknown)
        assertFalse(match.everyone)

        val every = AgentGroupEngine.parseMentions("@everyone 请各自给出结论", members, roster)
        assertTrue(every.everyone)
        assertEquals(listOf("a", "b", "c"), every.memberIds)

        val all = AgentGroupEngine.parseMentions("@all", members, roster)
        assertTrue(all.everyone)

        val emailOnly = AgentGroupEngine.parseMentions("mail dev@Reviewer for details", members, roster)
        assertTrue(emailOnly.memberIds.isEmpty())
        assertFalse(emailOnly.everyone)

        // A roster name that is a prefix of a longer Latin token must not match.
        val prefix = AgentGroupEngine.parseMentions("@ReviewerBot please", members, roster)
        assertTrue(prefix.memberIds.isEmpty())
    }

    @Test fun mentionRoutingUsesLeadByDefaultAndCapsAgentHandoffs() {
        val g = group(routing = GroupRoutingMode.MENTION, handoffLimit = 1)
        val start = AgentGroupEngine.startTurn(g, roster, "开始评审", "2026-12-19", "2026-12")
        assertEquals(listOf("b"), start.pending)

        val afterLead = AgentGroupEngine.afterReply(
            g, roster, start, "b", "@架构师 看架构，@Reviewer 也一起看", "2026-12-19", "2026-12",
        )
        // handoffLimit = 1: only the first mentioned member is queued after the lead.
        assertEquals(listOf("a"), afterLead.pending)
        assertEquals(1, afterLead.handoffs)
        assertEquals(setOf("b"), afterLead.spoken)
        assertEquals("a", AgentGroupEngine.nextSpeaker(afterLead))
        assertEquals(0, AgentGroupEngine.remainingHandoffs(g, afterLead))

        val afterA = AgentGroupEngine.afterReply(
            g, roster, afterLead, "a", "@Reviewer 请审查测试", "2026-12-19", "2026-12",
        )
        assertTrue(afterA.pending.isEmpty())
        assertNull(AgentGroupEngine.nextSpeaker(afterA))
    }

    @Test fun userMentionsSelectSpeakersWithoutSpendingHandoffs() {
        val g = group(routing = GroupRoutingMode.MENTION, handoffLimit = 1)
        val start = AgentGroupEngine.startTurn(g, roster, "@Reviewer 先看，@架构师 补充", "2026-12-19", "2026-12")
        assertEquals(listOf("c", "a"), start.pending)
        assertEquals(0, start.handoffs)

        val afterC = AgentGroupEngine.afterReply(g, roster, start, "c", "结论：通过", "2026-12-19", "2026-12")
        assertEquals(listOf("a"), afterC.pending)
        assertEquals(0, afterC.handoffs)
    }

    @Test fun roundRobinAndPanelRunEveryMemberOnceAndIgnoreMentions() {
        for (mode in listOf(GroupRoutingMode.ROUND_ROBIN, GroupRoutingMode.PANEL)) {
            val g = group(routing = mode, handoffLimit = 6)
            var state = AgentGroupEngine.startTurn(g, roster, "@架构师 只叫一个人", "2026-12-19", "2026-12")
            assertEquals(mode.name, listOf("a", "b", "c"), state.pending)
            state = AgentGroupEngine.afterReply(g, roster, state, "a", "@测试员 交接", "2026-12-19", "2026-12")
            assertEquals(mode.name, listOf("b", "c"), state.pending)
            assertEquals(mode.name, 0, state.handoffs)
            state = AgentGroupEngine.afterReply(g, roster, state, "b", "@a", "2026-12-19", "2026-12")
            assertEquals(mode.name, listOf("c"), state.pending)
            state = AgentGroupEngine.afterReply(g, roster, state, "c", "@General Sub Agent @架构师", "2026-12-19", "2026-12")
            assertTrue(mode.name, state.pending.isEmpty())
            assertNull(AgentGroupEngine.nextSpeaker(state))
        }
    }

    @Test fun moderatedRoundLetsTheLeadOpenAndCloseAfterSpecialists() {
        val g = group(routing = GroupRoutingMode.MODERATED, leadId = "b", handoffLimit = 2)
        var state = AgentGroupEngine.startTurn(g, roster, "请评审发布", "2026-12-19", "2026-12")
        assertEquals(listOf("b"), state.pending)

        state = AgentGroupEngine.afterReply(
            g, roster, state, "b", "@架构师 看架构，@Reviewer 看回归", "2026-12-19", "2026-12",
        )
        assertEquals(listOf("a", "c"), state.pending)
        assertTrue(state.leadClosing)
        assertEquals(2, state.handoffs)

        state = AgentGroupEngine.afterReply(g, roster, state, "a", "架构通过，@测试员 可复测", "2026-12-19", "2026-12")
        // Handoff budget is exhausted; "c" remains and the lead still owes the closing turn.
        assertEquals(listOf("c"), state.pending)
        assertTrue(state.leadClosing)

        state = AgentGroupEngine.afterReply(g, roster, state, "c", "回归通过", "2026-12-19", "2026-12")
        assertEquals(listOf("b"), state.pending)
        assertTrue(state.leadClosing)

        state = AgentGroupEngine.afterReply(g, roster, state, "b", "结论：可发布。@架构师 已归档", "2026-12-19", "2026-12")
        assertTrue(state.pending.isEmpty())
        assertFalse(state.leadClosing)
    }

    @Test fun moderatedLeadWithoutMentionsEndsTheRoundDirectly() {
        val g = group(routing = GroupRoutingMode.MODERATED, leadId = "b")
        val start = AgentGroupEngine.startTurn(g, roster, "今天天气如何", "2026-12-19", "2026-12")
        assertEquals(listOf("b"), start.pending)
        val done = AgentGroupEngine.afterReply(g, roster, start, "b", "晴，25 度。", "2026-12-19", "2026-12")
        assertTrue(done.pending.isEmpty())
        assertFalse(done.leadClosing)
    }

    @Test fun unexpectedSpeakerStopsTheRound() {
        val g = group()
        val start = AgentGroupEngine.startTurn(g, roster, "hi", "2026-12-19", "2026-12")
        val bad = AgentGroupEngine.afterReply(g, roster, start, "c", "越权发言", "2026-12-19", "2026-12")
        assertNotNull(bad.stoppedReason)
        assertTrue(bad.pending.isEmpty())
    }

    @Test fun pausedOrEmptyGroupsCannotStart() {
        val paused = group(status = GroupStatus.PAUSED)
        assertNotNull(AgentGroupEngine.startTurn(paused, roster, "hi", "2026-12-19", "2026-12").stoppedReason)
        val orphan = AgentGroup(name = "x", members = listOf(GroupMember("missing"), GroupMember("gone")))
        assertTrue(AgentGroupEngine.startTurn(orphan, roster, "hi", "2026-12-19", "2026-12").stoppedReason!!.contains("没有可用成员"))
    }

    @Test fun budgetWindowResetsAndStopsBeforeTheNextSpeaker() {
        var g = group(budget = GroupBudget(totalUsd = 1.0, dailyUsd = 0.5, monthlyUsd = 0.8))
        g = AgentGroupEngine.charge(g, 0.30, "2026-12-19", "2026-12")
        g = AgentGroupEngine.charge(g, 0.20, "2026-12-19", "2026-12")
        assertEquals(0.5, g.spentTodayUsd, 1e-9)
        assertEquals(0.5, g.spentMonthUsd, 1e-9)
        assertEquals(0.5, g.spentTotalUsd, 1e-9)
        assertTrue(AgentGroupEngine.budgetStopReason(g, "2026-12-19", "2026-12")!!.contains("每日"))

        // A new day resets only the daily window.
        g = AgentGroupEngine.charge(g, 0.10, "2026-12-20", "2026-12")
        assertEquals(0.10, g.spentTodayUsd, 1e-9)
        assertEquals(0.60, g.spentMonthUsd, 1e-9)
        assertNull(AgentGroupEngine.budgetStopReason(g, "2026-12-20", "2026-12"))

        // A new month resets daily + monthly, not the total.
        g = AgentGroupEngine.charge(g, 0.30, "2027-01-01", "2027-01")
        assertEquals(0.30, g.spentTodayUsd, 1e-9)
        assertEquals(0.30, g.spentMonthUsd, 1e-9)
        assertEquals(0.90, g.spentTotalUsd, 1e-9)
        assertNull(AgentGroupEngine.budgetStopReason(g, "2027-01-01", "2027-01"))

        g = AgentGroupEngine.charge(g, 0.20, "2027-01-01", "2027-01")
        assertTrue(AgentGroupEngine.budgetStopReason(g, "2027-01-01", "2027-01")!!.contains("总预算"))

        // Non-finite / negative costs cannot refund the budget.
        val same = AgentGroupEngine.charge(g, Double.NaN, "2027-01-01", "2027-01")
        assertEquals(g.spentTotalUsd, same.spentTotalUsd, 0.0)
        val refund = AgentGroupEngine.charge(g, -5.0, "2027-01-01", "2027-01")
        assertEquals(g.spentTotalUsd, refund.spentTotalUsd, 0.0)
    }

    @Test fun exhaustedBudgetStopsStartAndAfterReply() {
        val g = group(budget = GroupBudget(totalUsd = 1.0)).copy(spentTotalUsd = 1.0)
        val start = AgentGroupEngine.startTurn(g, roster, "hi", "2026-12-19", "2026-12")
        assertNotNull(start.stoppedReason)
        assertTrue(start.pending.isEmpty())

        val okGroup = group()
        val state = AgentGroupEngine.startTurn(okGroup, roster, "@a @c", "2026-12-19", "2026-12")
        val charged = AgentGroupEngine.charge(okGroup, 2.0, "2026-12-19", "2026-12")
            .copy(budget = GroupBudget(totalUsd = 1.0))
        val stopped = AgentGroupEngine.afterReply(charged, roster, state, "a", "回复", "2026-12-19", "2026-12")
        assertNotNull(stopped.stoppedReason)
        assertTrue(stopped.pending.isEmpty())
    }

    @Test fun taskBoardMovesAssignsAndRejectsInvalidTasks() {
        var g = group()
        val task = GroupTask(title = "  检查回归  ")
        g = AgentGroupEngine.putTask(g, task)
        assertEquals("检查回归", g.tasks.single().title)
        g = AgentGroupEngine.moveTask(g, task.id, GroupTaskStatus.DOING)
        g = AgentGroupEngine.assignTask(g, task.id, "c")
        assertEquals(GroupTaskStatus.DOING, g.tasks.single().status)
        assertEquals("c", g.tasks.single().ownerId)

        assertThrows(IllegalArgumentException::class.java) {
            AgentGroupEngine.putTask(g, GroupTask(title = "   "))
        }
        assertThrows(IllegalArgumentException::class.java) {
            AgentGroupEngine.putTask(g, GroupTask(title = "x".repeat(AgentGroupLimits.TASK_TITLE_MAX + 1)))
        }
        assertThrows(IllegalArgumentException::class.java) {
            AgentGroupEngine.moveTask(g, "missing", GroupTaskStatus.DONE)
        }
        val removed = AgentGroupEngine.removeTask(g, task.id)
        assertTrue(removed.tasks.isEmpty())
        assertThrows(IllegalArgumentException::class.java) {
            AgentGroupEngine.removeTask(removed, task.id)
        }
    }

    @Test fun speakerPromptCarriesGoalMemoBoardAndOnlyRecentTranscript() {
        var g = group()
        val task = GroupTask(title = "核对测试")
        g = AgentGroupEngine.moveTask(AgentGroupEngine.putTask(g, task), task.id, GroupTaskStatus.DOING)
        g = AgentGroupEngine.assignTask(g, task.id, "c")
        val transcript = listOf(
            GroupMessage(role = GroupMessage.ROLE_USER, text = "最早的一条" + "啊".repeat(300)),
            GroupMessage(role = GroupMessage.ROLE_AGENT, speakerId = "c", speakerName = "Reviewer", text = "最新的评审意见"),
        )
        val prompt = AgentGroupEngine.speakerPrompt(
            g, roster, "a", GroupTurnState(pending = listOf("a"), handoffs = 1), transcript,
        )
        assertTrue(prompt.contains("发布评审群"))
        assertTrue(prompt.contains("确认 1.16.13 可发布"))
        assertTrue(prompt.contains("回答控制在 200 字内"))
        assertTrue(prompt.contains("[~] 核对测试 @Reviewer"))
        assertTrue(prompt.contains("最新的评审意见"))
        assertTrue(prompt.contains("剩余 @ 交接次数：1"))
        assertTrue(prompt.contains("架构评审"))
        assertTrue(prompt.contains("@成员名"))

        val tiny = AgentGroupEngine.speakerPrompt(
            g, roster, "a", GroupTurnState(pending = listOf("a")), transcript, maxTranscriptChars = 200,
        )
        assertFalse(tiny.contains("最早的一条"))
        assertTrue(tiny.contains("最新的评审意见"))
        assertTrue(tiny.contains("圆桌") || tiny.contains("共同对话"))
    }

    @Test fun moderatedPromptTellsLeadToCloseAndSpecialistNotTo() {
        val g = group(routing = GroupRoutingMode.MODERATED, leadId = "b")
        val leadClosing = AgentGroupEngine.speakerPrompt(
            g, roster, "b", GroupTurnState(pending = listOf("b"), leadClosing = true),
            emptyList(),
        )
        assertTrue(leadClosing.contains("收口"))
        val specialist = AgentGroupEngine.speakerPrompt(
            g, roster, "a", GroupTurnState(pending = listOf("a")), emptyList(),
        )
        assertTrue(specialist.contains("主持人"))
    }

    @Test fun speakerPromptsSplitStableSystemFromDynamicUser() {
        val g = group()
        val first = AgentGroupEngine.speakerPrompts(
            g, roster, "a", GroupTurnState(round = 1, pending = listOf("a")), emptyList(),
        )
        val second = AgentGroupEngine.speakerPrompts(
            g, roster, "a", GroupTurnState(round = 2, pending = listOf("a"), handoffs = 1),
            listOf(GroupMessage(role = GroupMessage.ROLE_USER, text = "新消息")),
        )
        assertEquals(first.system, second.system)
        assertTrue(first.system.contains("发布评审群"))
        assertTrue(first.system.contains("回答控制在 200 字内"))
        assertTrue(first.system.contains("可 @ 的其他成员"))
        assertFalse(first.user.contains("发布评审群"))
        assertTrue(second.user.contains("新消息"))
        assertTrue(second.user.contains("第 2 轮"))
        assertTrue(second.user.contains("剩余 @ 交接次数：1"))

        val changedGoal = AgentGroupEngine.speakerPrompts(
            g.copy(goal = "换目标"), roster, "a", GroupTurnState(pending = listOf("a")), emptyList(),
        )
        assertTrue(changedGoal.system.contains("换目标"))
        assertFalse(first.system == changedGoal.system)

        val combined = AgentGroupEngine.speakerPrompt(g, roster, "a", GroupTurnState(pending = listOf("a")), emptyList())
        assertTrue(combined.startsWith(first.system))
        assertTrue(combined.contains("[任务看板]"))
        assertTrue(combined.contains("[共同对话（最近内容）]"))
    }

    @Test fun transcriptWindowKeepsStablePrefixAcrossAppends() {
        val g = group()
        val many = (0 until 80).map { i ->
            val user = i % 2 == 0
            GroupMessage(
                round = 1,
                role = if (user) GroupMessage.ROLE_USER else GroupMessage.ROLE_AGENT,
                speakerId = if (user) null else "a",
                speakerName = if (user) "" else "架构师",
                text = "消息$i " + "内容".repeat(60),
            )
        }
        val first = AgentGroupEngine.speakerPrompts(
            g, roster, "b", GroupTurnState(round = 1, pending = listOf("b")), many, maxTranscriptChars = 3000,
        )
        val next = many + GroupMessage(round = 1, role = GroupMessage.ROLE_AGENT, speakerId = "c", speakerName = "Reviewer", text = "新增消息")
        val second = AgentGroupEngine.speakerPrompts(
            g, roster, "b", GroupTurnState(round = 1, pending = listOf("b"), handoffs = 1), next, maxTranscriptChars = 3000,
        )
        var common = 0
        val limit = minOf(first.user.length, second.user.length)
        while (common < limit && first.user[common] == second.user[common]) common++
        // The shared prefix covers the anchored transcript; only the tail counters/instructions differ.
        assertTrue("common=$common of ${first.user.length}", common > first.user.length / 2)
        assertTrue(first.user.contains("[本轮]"))
        assertTrue(first.user.indexOf("[共同对话（最近内容）]") < first.user.indexOf("[本轮]"))
        assertTrue(second.user.contains("新增消息"))
        // Repeated calls with unchanged history are byte-identical (pure cache hit).
        val again = AgentGroupEngine.speakerPrompts(
            g, roster, "b", GroupTurnState(round = 1, pending = listOf("b")), many, maxTranscriptChars = 3000,
        )
        assertEquals(first, again)
    }

    @Test fun exportAndSearchIncludeBoardAndSkipSystemNotes() {
        var g = group()
        val task = GroupTask(title = "补发布说明")
        g = AgentGroupEngine.putTask(g, task)
        g = AgentGroupEngine.moveTask(g, task.id, GroupTaskStatus.DONE)
        val messages = listOf(
            GroupMessage(role = GroupMessage.ROLE_USER, text = "请检查 Build 产物"),
            GroupMessage(role = GroupMessage.ROLE_SYSTEM, text = "内部系统记录"),
            GroupMessage(
                role = GroupMessage.ROLE_AGENT, speakerId = "c", speakerName = "Reviewer",
                text = "发现一个 build 回归，已附日志", mentions = listOf("a"), costUsd = 0.0012,
            ),
        )
        val md = AgentGroupEngine.exportMarkdown(g, roster, messages)
        assertTrue(md.contains("# 发布评审群"))
        assertTrue(md.contains("## 目标"))
        assertTrue(md.contains("- [x] 补发布说明"))
        assertTrue(md.contains("### Reviewer · $0.0012"))
        assertTrue(md.contains("发现一个 build 回归"))
        assertFalse(md.contains("内部系统记录"))

        assertEquals(1, AgentGroupEngine.searchMessages(messages, "回归").size)
        assertTrue(AgentGroupEngine.searchMessages(messages, "  ").isEmpty())
        assertTrue(AgentGroupEngine.searchMessages(messages, "不存在").isEmpty())
    }

    @Test fun templatesOfferBoundedRoles() {
        assertTrue(AgentGroupTemplates.all.size >= 4)
        for (template in AgentGroupTemplates.all) {
            assertTrue(template.roles.size in AgentGroupLimits.MIN_MEMBERS..AgentGroupLimits.MAX_MEMBERS)
            assertTrue(template.goal.isNotBlank())
        }
    }

    @Test fun codecRoundTripsGroupTasksBudgetAndMessages() {
        var g = group(routing = GroupRoutingMode.MODERATED, budget = GroupBudget(2.0, 0.5, 10.0))
        val task = GroupTask(title = "复核日志")
        g = AgentGroupEngine.assignTask(AgentGroupEngine.putTask(g, task), task.id, "c")
        g = AgentGroupEngine.charge(g, 0.25, "2026-12-19", "2026-12").copy(memo = "新备忘录")
        val decoded = AgentGroupCodec.decodeGroup(AgentGroupCodec.encodeGroup(g))
        assertEquals(g, decoded)

        val messages = listOf(
            GroupMessage(round = 1, role = GroupMessage.ROLE_USER, text = "开始"),
            GroupMessage(
                round = 1, role = GroupMessage.ROLE_AGENT, speakerId = "a", speakerName = "架构师",
                text = "已完成", mentions = listOf("b"), costUsd = 0.01, createdAt = 123L,
            ),
        )
        assertEquals(messages, AgentGroupCodec.decodeMessages(AgentGroupCodec.encodeMessages(messages)))
    }

    @Test fun tokenBudgetTracksUsageAndResetsWindows() {
        var g = group(budget = GroupBudget(totalTokens = 1_000, dailyTokens = 400, monthlyTokens = 800))
        g = AgentGroupEngine.chargeUsage(g, 0.0, 250, "2026-12-19", "2026-12")
        assertEquals(250L, g.spentTotalTokens)
        assertEquals(250L, g.spentTodayTokens)
        assertNull(AgentGroupEngine.budgetStopReason(g, "2026-12-19", "2026-12"))

        g = AgentGroupEngine.chargeUsage(g, 0.0, 200, "2026-12-19", "2026-12")
        assertTrue(AgentGroupEngine.budgetStopReason(g, "2026-12-19", "2026-12")!!.contains("每日 token"))

        // New day resets only the daily token window.
        g = AgentGroupEngine.chargeUsage(g, 0.0, 100, "2026-12-20", "2026-12")
        assertEquals(100L, g.spentTodayTokens)
        assertEquals(550L, g.spentMonthTokens)
        assertNull(AgentGroupEngine.budgetStopReason(g, "2026-12-20", "2026-12"))

        // New month resets daily + monthly tokens, not total tokens.
        g = AgentGroupEngine.chargeUsage(g, 0.0, 300, "2027-01-01", "2027-01")
        assertEquals(300L, g.spentMonthTokens)
        assertEquals(850L, g.spentTotalTokens)
        assertNull(AgentGroupEngine.budgetStopReason(g, "2027-01-01", "2027-01"))

        g = AgentGroupEngine.chargeUsage(g, 0.0, 200, "2027-01-01", "2027-01")
        assertTrue(AgentGroupEngine.budgetStopReason(g, "2027-01-01", "2027-01")!!.contains("总 token"))

        // Negative token counts cannot refund quota.
        val refund = AgentGroupEngine.chargeUsage(g, 0.0, -100, "2027-01-01", "2027-01")
        assertEquals(g.spentTotalTokens, refund.spentTotalTokens)
    }

    @Test fun tokenBudgetRoundTripsThroughCodecAndOldPayloadsStillLoad() {
        val g = group(budget = GroupBudget(totalUsd = 2.0, totalTokens = 5_000, dailyTokens = 1_000))
            .copy(spentTotalTokens = 123, spentTodayTokens = 45, spentMonthTokens = 67)
        val encoded = AgentGroupCodec.encodeGroup(g)
        assertEquals(g, AgentGroupCodec.decodeGroup(encoded))

        // A payload written before token fields existed decodes with zero usage and no token limits.
        val legacy = JSONObject(encoded).apply {
            remove("spentTotalTokens"); remove("spentTodayTokens"); remove("spentMonthTokens")
            put("budget", JSONObject().put("totalUsd", 2.0))
        }
        val decoded = AgentGroupCodec.decodeGroup(legacy.toString())!!
        assertEquals(0L, decoded.spentTotalTokens)
        assertNull(decoded.budget.totalTokens)
        assertEquals(2.0, decoded.budget.totalUsd!!, 0.0)

        val message = GroupMessage(
            role = GroupMessage.ROLE_AGENT, speakerId = "a", speakerName = "架构师",
            text = "完成", tokens = 321, modelLabel = "fake-model",
        )
        val roundTrip = AgentGroupCodec.decodeMessages(AgentGroupCodec.encodeMessages(listOf(message)))!!.single()
        assertEquals(321, roundTrip.tokens)
        assertEquals("fake-model", roundTrip.modelLabel)
    }

    @Test fun rulesValidateGroupFieldsAndNormalize() {
        val created = AgentGroupRules.create(
            name = "  研发群  ",
            goal = "  完成功能  ",
            members = listOf(GroupMember(" a ", " 开发 "), GroupMember("b")),
            budget = GroupBudget(totalUsd = Double.NaN, dailyTokens = 0, monthlyTokens = 100),
        )
        assertEquals("研发群", created.name)
        assertEquals("完成功能", created.goal)
        assertEquals(listOf("a", "b"), created.members.map { it.agentId })
        assertNull(created.budget.totalUsd)
        assertNull(created.budget.dailyTokens)
        assertEquals(100L, created.budget.monthlyTokens)

        assertThrows(IllegalArgumentException::class.java) {
            AgentGroupRules.create(name = "x", members = listOf(GroupMember("a")))
        }
        assertThrows(IllegalArgumentException::class.java) {
            AgentGroupRules.create(name = "x", members = listOf(GroupMember("a"), GroupMember("a")))
        }
        assertThrows(IllegalArgumentException::class.java) {
            AgentGroupRules.create(
                name = "x", members = listOf(GroupMember("a"), GroupMember("b")), leadId = "c",
            )
        }
        assertThrows(IllegalArgumentException::class.java) {
            AgentGroupRules.create(name = "   ", members = listOf(GroupMember("a"), GroupMember("b")))
        }
        assertThrows(IllegalArgumentException::class.java) {
            AgentGroupRules.create(
                name = "x", members = listOf(GroupMember("a"), GroupMember("b")),
                handoffLimit = AgentGroupLimits.MAX_HANDOFFS + 1,
            )
        }

        val edited = AgentGroupRules.editSettings(
            group = created,
            name = "新名字",
            goal = "新目标",
            memo = "备忘",
            routing = GroupRoutingMode.PANEL,
            leadId = "b",
            members = created.members,
            handoffLimit = 4,
            budget = GroupBudget(totalTokens = 2_000),
        )
        assertEquals("新名字", edited.name)
        assertEquals(GroupRoutingMode.PANEL, edited.routing)
        assertEquals("b", edited.leadId)
        assertEquals(2_000L, edited.budget.totalTokens)
        assertEquals(GroupStatus.PAUSED, AgentGroupRules.setStatus(edited, GroupStatus.PAUSED).status)
    }

    @Test fun rulesEstimateTokensConservatively() {
        assertEquals(0, AgentGroupRules.estimateTokens(""))
        assertEquals(1, AgentGroupRules.estimateTokens("a"))
        assertEquals(25, AgentGroupRules.estimateTokens("a".repeat(100)))
        assertEquals(100, AgentGroupRules.estimateTokens("中".repeat(100)))
        assertTrue(AgentGroupRules.estimateTokens("中文") > AgentGroupRules.estimateTokens("ab"))
    }

    @Test fun memberAvatarAndModelOverrideRoundTripAndValidate() {
        val g = group().copy(
            members = listOf(
                GroupMember("a", "架构评审", "🧠", "mg-strong"),
                GroupMember("b", "主持与收口"),
            ),
        )
        val decoded = AgentGroupCodec.decodeGroup(AgentGroupCodec.encodeGroup(g))!!
        assertEquals(g, decoded)
        assertEquals("🧠", decoded.members.first().avatar)
        assertEquals("mg-strong", decoded.members.first().modelGroupId)

        // A member written before avatar / model fields existed still loads.
        val legacy = JSONObject(AgentGroupCodec.encodeGroup(g)).apply {
            val member = getJSONArray("members").getJSONObject(0)
            member.remove("avatar")
            member.remove("modelGroupId")
        }
        val old = AgentGroupCodec.decodeGroup(legacy.toString())!!
        assertEquals("", old.members.first().avatar)
        assertNull(old.members.first().modelGroupId)

        assertThrows(IllegalArgumentException::class.java) {
            AgentGroupRules.normalize(g.copy(members = listOf(
                GroupMember("a", "x", "x".repeat(AgentGroupLimits.AVATAR_MAX + 1)),
                GroupMember("b"),
            )))
        }
        assertThrows(IllegalArgumentException::class.java) {
            AgentGroupRules.normalize(g.copy(members = listOf(
                GroupMember("a", "x", modelGroupId = "m".repeat(AgentGroupLimits.MODEL_GROUP_ID_MAX + 1)),
                GroupMember("b"),
            )))
        }
    }

    @Test fun codecRejectsCorruptGroupsWithoutPartialLoad() {
        val good = JSONObject(AgentGroupCodec.encodeGroup(group()))
        for (bad in listOf(
            "",
            "{}",
            JSONObject().put("version", 2).toString(),
            JSONObject(good.toString()).apply { put("routing", "unknown") }.toString(),
            JSONObject(good.toString()).apply { put("version", 1); put("members", org.json.JSONArray()) }.toString(),
            JSONObject(good.toString()).apply { put("version", 1); put("handoffLimit", 99) }.toString(),
            JSONObject(good.toString()).apply { remove("createdAt") }.toString(),
        )) {
            assertNull(bad, AgentGroupCodec.decodeGroup(bad))
        }
        assertNull(AgentGroupCodec.decodeMessages("{not an array"))
    }
}
