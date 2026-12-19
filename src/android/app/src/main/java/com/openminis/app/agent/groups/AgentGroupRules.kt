package com.openminis.app.agent.groups

/**
 * Validation and small edits for durable [AgentGroup] records. Kept here so the
 * UI, orchestrator and codec agree on what a valid group is.
 */
object AgentGroupRules {

    /** Validates user-editable fields and returns a normalized copy. Throws on invalid input. */
    fun normalize(group: AgentGroup): AgentGroup {
        val name = group.name.trim()
        require(name.isNotEmpty()) { "群组名称不能为空。" }
        require(name.length <= AgentGroupLimits.NAME_MAX) { "群组名称最多 ${AgentGroupLimits.NAME_MAX} 字。" }
        val goal = group.goal.trim()
        require(goal.length <= AgentGroupLimits.GOAL_MAX) { "群目标最多 ${AgentGroupLimits.GOAL_MAX} 字。" }
        val memo = group.memo.trim()
        require(memo.length <= AgentGroupLimits.MEMO_MAX) { "群备忘录最多 ${AgentGroupLimits.MEMO_MAX} 字。" }
        require(group.members.size in AgentGroupLimits.MIN_MEMBERS..AgentGroupLimits.MAX_MEMBERS) {
            "群组需要 ${AgentGroupLimits.MIN_MEMBERS}–${AgentGroupLimits.MAX_MEMBERS} 名成员。"
        }
        val seen = HashSet<String>()
        val members = group.members.map { member ->
            val id = member.agentId.trim()
            require(id.isNotEmpty()) { "成员 id 不能为空。" }
            require(seen.add(id)) { "成员不能重复。" }
            val role = member.role.trim()
            require(role.length <= AgentGroupLimits.ROLE_MAX) { "成员职责最多 ${AgentGroupLimits.ROLE_MAX} 字。" }
            val avatar = member.avatar.trim()
            require(avatar.length <= AgentGroupLimits.AVATAR_MAX) { "头像最多 ${AgentGroupLimits.AVATAR_MAX} 个字符。" }
            val modelGroupId = member.modelGroupId?.trim()?.takeIf { it.isNotEmpty() }
            require(modelGroupId == null || modelGroupId.length <= AgentGroupLimits.MODEL_GROUP_ID_MAX) {
                "模型组 id 过长。"
            }
            GroupMember(id, role, avatar, modelGroupId)
        }
        val lead = group.leadId?.trim()?.takeIf { it.isNotEmpty() }
        require(lead == null || lead in seen) { "主持人必须是群成员。" }
        require(group.handoffLimit in 0..AgentGroupLimits.MAX_HANDOFFS) {
            "交接次数须在 0–${AgentGroupLimits.MAX_HANDOFFS} 之间。"
        }
        return group.copy(
            name = name,
            goal = goal,
            memo = memo,
            members = members,
            leadId = lead,
            budget = group.budget.sanitized(),
        )
    }

    /** Creates a validated ACTIVE group. */
    fun create(
        name: String,
        goal: String = "",
        memo: String = "",
        routing: GroupRoutingMode = GroupRoutingMode.MENTION,
        leadId: String? = null,
        members: List<GroupMember>,
        handoffLimit: Int = AgentGroupLimits.DEFAULT_HANDOFFS,
        budget: GroupBudget = GroupBudget(),
    ): AgentGroup = normalize(
        AgentGroup(
            name = name,
            goal = goal,
            memo = memo,
            routing = routing,
            leadId = leadId,
            members = members,
            handoffLimit = handoffLimit,
            budget = budget,
        ),
    )

    /** Replaces the user-editable settings of an existing group, preserving usage and tasks. */
    fun editSettings(
        group: AgentGroup,
        name: String,
        goal: String,
        memo: String,
        routing: GroupRoutingMode,
        leadId: String?,
        members: List<GroupMember>,
        handoffLimit: Int,
        budget: GroupBudget,
    ): AgentGroup = normalize(
        group.copy(
            name = name,
            goal = goal,
            memo = memo,
            routing = routing,
            leadId = leadId,
            members = members,
            handoffLimit = handoffLimit,
            budget = budget.sanitized(),
            updatedAt = System.currentTimeMillis(),
        ),
    )

    fun setStatus(group: AgentGroup, status: GroupStatus): AgentGroup = group.copy(
        status = status,
        updatedAt = System.currentTimeMillis(),
    )

    /**
     * Conservative token estimate used only when a provider stream omits usage:
     * ASCII text is ~4 chars per token, non-ASCII (CJK, emoji) is closer to one
     * token per character, matching the FreeHand runtime's estimator.
     */
    fun estimateTokens(text: String): Int {
        if (text.isEmpty()) return 0
        var quarterTokens = 0L
        for (ch in text) {
            quarterTokens += if (ch.code < 128) 1L else 4L
        }
        return ((quarterTokens + 3L) / 4L).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
    }
}
