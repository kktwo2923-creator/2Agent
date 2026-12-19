package com.openminis.app.agent.groups

import java.util.UUID

/**
 * Bounds for one Agent Group. Mirrors the product frame of a Grok-Bot style room
 * (dsh-grok-bot: 2–6 resident agents, one lead, a bounded per-round hand-off count)
 * while keeping the values here usable by the future store, tool schemas and UI.
 */
object AgentGroupLimits {
    const val MIN_MEMBERS = 2
    const val MAX_MEMBERS = 6
    const val NAME_MAX = 60
    const val ROLE_MAX = 80
    const val AVATAR_MAX = 8
    const val MODEL_GROUP_ID_MAX = 120
    const val GOAL_MAX = 1000
    const val MEMO_MAX = 2000
    const val TASK_TITLE_MAX = 200
    const val MAX_TASKS = 50
    const val MAX_HANDOFFS = 6
    const val DEFAULT_HANDOFFS = 2
    const val MESSAGE_MAX = 12_000

    /** Follow-up messages a person can queue while the current round is still running. */
    const val QUEUE_MAX = 5
    const val PROMPT_TRANSCRIPT_CHARS = 12_000
}

/** [wire] is the persisted value and must stay stable; labels are presentation only. */
enum class GroupRoutingMode(val wire: String, val label: String) {
    MENTION("mention", "智能 @ 路由"),
    ROUND_ROBIN("round_robin", "依次发言"),
    PANEL("panel", "全员圆桌"),
    MODERATED("moderated", "主持人主导");

    companion object {
        fun fromWire(value: String?): GroupRoutingMode? = entries.firstOrNull { it.wire == value }
    }
}

enum class GroupStatus(val wire: String, val label: String) {
    ACTIVE("active", "进行中"),
    PAUSED("paused", "已暂停"),
    DONE("done", "已完成");

    companion object {
        fun fromWire(value: String?): GroupStatus? = entries.firstOrNull { it.wire == value }
    }
}

enum class GroupTaskStatus(val wire: String, val label: String) {
    TODO("todo", "待办"),
    DOING("doing", "进行中"),
    DONE("done", "已完成");

    companion object {
        fun fromWire(value: String?): GroupTaskStatus? = entries.firstOrNull { it.wire == value }
    }
}

/** A seat in a group. The identity and model come from the existing SubAgentDefinition roster. */
data class GroupMember(
    val agentId: String,
    /** Optional free-text duty inside this group, e.g. "architecture reviewer". */
    val role: String = "",
    /** Optional emoji avatar; empty falls back to generated initials. */
    val avatar: String = "",
    /**
     * Per-group model override (a Model Group id). Null keeps the sub agent's own
     * pinned group / default resolution, so one member can run a cheaper or
     * stronger model than its global definition.
     */
    val modelGroupId: String? = null,
)

data class GroupTask(
    val id: String = UUID.randomUUID().toString(),
    val title: String,
    val status: GroupTaskStatus = GroupTaskStatus.TODO,
    val ownerId: String? = null,
    val createdAt: Long = System.currentTimeMillis(),
    val updatedAt: Long = System.currentTimeMillis(),
)

/** All limits are optional; null means unlimited for that dimension. */
data class GroupBudget(
    val totalUsd: Double? = null,
    val dailyUsd: Double? = null,
    val monthlyUsd: Double? = null,
    /** Token ceilings, measured from provider-reported usage; null = unlimited. */
    val totalTokens: Long? = null,
    val dailyTokens: Long? = null,
    val monthlyTokens: Long? = null,
) {
    /** Drops non-finite or non-positive values so a malformed limit cannot disable the guard. */
    fun sanitized(): GroupBudget = GroupBudget(
        totalUsd = totalUsd.positiveOrNull(),
        dailyUsd = dailyUsd.positiveOrNull(),
        monthlyUsd = monthlyUsd.positiveOrNull(),
        totalTokens = totalTokens.positiveOrNull(),
        dailyTokens = dailyTokens.positiveOrNull(),
        monthlyTokens = monthlyTokens.positiveOrNull(),
    )
}

private fun Double?.positiveOrNull(): Double? = this?.takeIf { it.isFinite() && it > 0.0 }

private fun Long?.positiveOrNull(): Long? = this?.takeIf { it > 0L }

/**
 * One Agent Group. This is the durable room record; its messages live in a separate
 * append-only log so saving a goal edit or task update does not rewrite the transcript.
 *
 * [dayKey] / [monthKey] are supplied by the host (e.g. yyyy-MM-dd / yyyy-MM) so budget
 * resets do not depend on a particular timezone implementation inside this module.
 */
data class AgentGroup(
    val id: String = UUID.randomUUID().toString(),
    val name: String,
    val goal: String = "",
    /** Human-maintained, always-injected group instruction. Higher priority than chat text. */
    val memo: String = "",
    val routing: GroupRoutingMode = GroupRoutingMode.MENTION,
    /** Lead/moderator agent id; null falls back to the first enabled member. */
    val leadId: String? = null,
    val members: List<GroupMember> = emptyList(),
    val handoffLimit: Int = AgentGroupLimits.DEFAULT_HANDOFFS,
    val status: GroupStatus = GroupStatus.ACTIVE,
    val tasks: List<GroupTask> = emptyList(),
    val budget: GroupBudget = GroupBudget(),
    val spentTotalUsd: Double = 0.0,
    val spentTodayUsd: Double = 0.0,
    val spentMonthUsd: Double = 0.0,
    val spentTotalTokens: Long = 0L,
    val spentTodayTokens: Long = 0L,
    val spentMonthTokens: Long = 0L,
    val dayKey: String = "",
    val monthKey: String = "",
    val createdAt: Long = System.currentTimeMillis(),
    val updatedAt: Long = System.currentTimeMillis(),
)

/** Who may speak next. [pending] is a queue; the first id is the current/next speaker. */
data class GroupTurnState(
    val round: Int = 1,
    val pending: List<String> = emptyList(),
    val spoken: Set<String> = emptySet(),
    val handoffs: Int = 0,
    /** Moderated mode: the lead still owes a closing turn after specialists finish. */
    val leadClosing: Boolean = false,
    val stoppedReason: String? = null,
)

data class GroupMessage(
    val id: String = UUID.randomUUID().toString(),
    val round: Int = 0,
    /** user | agent | system */
    val role: String,
    val speakerId: String? = null,
    val speakerName: String = "",
    val text: String,
    val mentions: List<String> = emptyList(),
    val costUsd: Double = 0.0,
    /** Provider-reported input+output tokens for this reply (0 when unavailable). */
    val tokens: Int = 0,
    /** Short model label for the bubble, e.g. "gpt-5.4" or "claude-sonnet-4-5". */
    val modelLabel: String = "",
    val createdAt: Long = System.currentTimeMillis(),
) {
    companion object {
        const val ROLE_USER = "user"
        const val ROLE_AGENT = "agent"
        const val ROLE_SYSTEM = "system"
    }
}

/** One-click role presets. The UI maps these names to existing sub agents when creating a group. */
data class GroupTemplateRole(val name: String, val role: String)

data class GroupTemplate(
    val id: String,
    val title: String,
    val description: String,
    val goal: String,
    val memo: String = "",
    val roles: List<GroupTemplateRole>,
)

object AgentGroupTemplates {
    val FEATURE_WORK = GroupTemplate(
        id = "feature",
        title = "功能开发",
        description = "拆解需求、实现、评审、验证，最后由主持人收口。",
        goal = "交付一个可运行、可验证的功能实现，并列出验证结果。",
        roles = listOf(
            GroupTemplateRole("Planner", "拆解任务、维护任务看板并汇总结果"),
            GroupTemplateRole("Implementer", "实现代码与配置，给出可复查的改动"),
            GroupTemplateRole("Reviewer", "审查正确性、边界和回归风险"),
            GroupTemplateRole("Verifier", "运行测试或复核证据，报告未解决问题"),
        ),
    )

    val RELEASE_REVIEW = GroupTemplate(
        id = "release_review",
        title = "发布评审",
        description = "从风险、回归、文档和回滚四个角度看一次发布。",
        goal = "确认本次发布是否可上线；列出阻塞项、风险和回滚方案。",
        roles = listOf(
            GroupTemplateRole("Release Lead", "主持评审并给出 go / no-go 结论"),
            GroupTemplateRole("Risk Reviewer", "寻找回归、兼容性和安全风险"),
            GroupTemplateRole("QA Reviewer", "核对测试覆盖与验收证据"),
            GroupTemplateRole("Docs Reviewer", "核对发布说明与用户可见变更"),
        ),
    )

    val RESEARCH = GroupTemplate(
        id = "research",
        title = "资料调研",
        description = "多方独立查证，再交叉核对并形成结论。",
        goal = "围绕给定问题收集可追溯证据，区分事实、推测与未知项。",
        roles = listOf(
            GroupTemplateRole("Lead Researcher", "拆解问题并在最后综合结论"),
            GroupTemplateRole("Source Scout", "寻找一手资料与反例"),
            GroupTemplateRole("Fact Checker", "核对数字、引用与冲突信息"),
        ),
    )

    val WRITING = GroupTemplate(
        id = "writing",
        title = "内容撰写",
        description = "大纲、初稿、事实核对与润色分工协作。",
        goal = "完成一篇结构清晰、事实准确、语气一致的内容稿。",
        roles = listOf(
            GroupTemplateRole("Editor", "定大纲、统筹风格并最终收口"),
            GroupTemplateRole("Writer", "产出正文初稿"),
            GroupTemplateRole("Fact Checker", "核对事实、引用与数字"),
            GroupTemplateRole("Stylist", "压缩冗余、统一语气与格式"),
        ),
    )

    val all: List<GroupTemplate> = listOf(FEATURE_WORK, RELEASE_REVIEW, RESEARCH, WRITING)
}
