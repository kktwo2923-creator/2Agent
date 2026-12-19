package com.openminis.app.agent.groups

import org.json.JSONArray
import org.json.JSONObject

/**
 * JSON wire format for Agent Groups and their transcript.
 *
 * The format is deliberately boring and versionable: every optional field is
 * omitted when absent, and every decoder returns null on corrupt input rather
 * than half-loading a group whose budget or member list cannot be trusted.
 */
object AgentGroupCodec {
    private const val VERSION = 1

    fun encodeGroup(group: AgentGroup): String {
        val json = JSONObject()
        json.put("version", VERSION)
        json.put("id", group.id)
        json.put("name", group.name)
        json.put("goal", group.goal)
        json.put("memo", group.memo)
        json.put("routing", group.routing.wire)
        group.leadId?.let { json.put("leadId", it) }
        json.put("members", JSONArray().apply {
            for (member in group.members) {
                put(
                    JSONObject()
                        .put("agentId", member.agentId)
                        .put("role", member.role)
                        .put("avatar", member.avatar)
                        .apply { member.modelGroupId?.let { put("modelGroupId", it) } },
                )
            }
        })
        json.put("handoffLimit", group.handoffLimit)
        json.put("status", group.status.wire)
        json.put("tasks", JSONArray().apply {
            for (task in group.tasks) put(encodeTask(task))
        })
        json.put("budget", encodeBudget(group.budget))
        json.put("spentTotalUsd", group.spentTotalUsd)
        json.put("spentTodayUsd", group.spentTodayUsd)
        json.put("spentMonthUsd", group.spentMonthUsd)
        json.put("spentTotalTokens", group.spentTotalTokens)
        json.put("spentTodayTokens", group.spentTodayTokens)
        json.put("spentMonthTokens", group.spentMonthTokens)
        json.put("dayKey", group.dayKey)
        json.put("monthKey", group.monthKey)
        json.put("createdAt", group.createdAt)
        json.put("updatedAt", group.updatedAt)
        return json.toString()
    }

    fun decodeGroup(raw: String): AgentGroup? {
        return try {
            val json = JSONObject(raw)
            val version = json.optInt("version", 0)
            if (version != VERSION) return null
            val routing = GroupRoutingMode.fromWire(json.getString("routing")) ?: return null
            val status = GroupStatus.fromWire(json.getString("status")) ?: return null
            val name = json.getString("name").trim()
            if (name.isEmpty() || name.length > AgentGroupLimits.NAME_MAX) return null
            val goal = json.optString("goal", "")
            val memo = json.optString("memo", "")
            if (goal.length > AgentGroupLimits.GOAL_MAX || memo.length > AgentGroupLimits.MEMO_MAX) return null
            val membersJson = json.getJSONArray("members")
            val members = ArrayList<GroupMember>(membersJson.length())
            val seen = HashSet<String>()
            for (i in 0 until membersJson.length()) {
                val m = membersJson.getJSONObject(i)
                val agentId = m.getString("agentId").trim()
                val role = m.optString("role", "")
                val avatar = m.optString("avatar", "")
                val modelGroupId = if (m.has("modelGroupId") && !m.isNull("modelGroupId")) {
                    m.getString("modelGroupId").trim().takeIf { it.isNotEmpty() }
                } else null
                if (agentId.isEmpty() || !seen.add(agentId) || role.length > AgentGroupLimits.ROLE_MAX) return null
                if (avatar.length > AgentGroupLimits.AVATAR_MAX ||
                    (modelGroupId != null && modelGroupId.length > AgentGroupLimits.MODEL_GROUP_ID_MAX)
                ) return null
                members.add(GroupMember(agentId, role, avatar, modelGroupId))
            }
            if (members.size !in AgentGroupLimits.MIN_MEMBERS..AgentGroupLimits.MAX_MEMBERS) return null
            val handoff = json.getInt("handoffLimit")
            if (handoff !in 0..AgentGroupLimits.MAX_HANDOFFS) return null
            val leadId = if (json.has("leadId") && !json.isNull("leadId")) json.getString("leadId") else null
            val tasksJson = json.optJSONArray("tasks") ?: JSONArray()
            if (tasksJson.length() > AgentGroupLimits.MAX_TASKS) return null
            val tasks = ArrayList<GroupTask>(tasksJson.length())
            for (i in 0 until tasksJson.length()) {
                tasks.add(decodeTask(tasksJson.getJSONObject(i)) ?: return null)
            }
            val budget = decodeBudget(json.optJSONObject("budget")) ?: return null
            AgentGroup(
                id = json.getString("id"),
                name = name,
                goal = goal,
                memo = memo,
                routing = routing,
                leadId = leadId,
                members = members,
                handoffLimit = handoff,
                status = status,
                tasks = tasks,
                budget = budget,
                spentTotalUsd = json.optDouble("spentTotalUsd", 0.0).finiteNonNegative(),
                spentTodayUsd = json.optDouble("spentTodayUsd", 0.0).finiteNonNegative(),
                spentMonthUsd = json.optDouble("spentMonthUsd", 0.0).finiteNonNegative(),
                spentTotalTokens = json.optLong("spentTotalTokens", 0L).coerceAtLeast(0L),
                spentTodayTokens = json.optLong("spentTodayTokens", 0L).coerceAtLeast(0L),
                spentMonthTokens = json.optLong("spentMonthTokens", 0L).coerceAtLeast(0L),
                dayKey = json.optString("dayKey", ""),
                monthKey = json.optString("monthKey", ""),
                createdAt = json.getLong("createdAt"),
                updatedAt = json.getLong("updatedAt"),
            )
        } catch (_: Exception) {
            null
        }
    }

    fun encodeMessages(messages: List<GroupMessage>): String = JSONArray().apply {
        for (message in messages) put(encodeMessage(message))
    }.toString()

    fun decodeMessages(raw: String): List<GroupMessage>? {
        return try {
            val array = JSONArray(raw)
            val out = ArrayList<GroupMessage>(array.length())
            for (i in 0 until array.length()) {
                out.add(decodeMessage(array.getJSONObject(i)) ?: return null)
            }
            out
        } catch (_: Exception) {
            null
        }
    }

    private fun encodeTask(task: GroupTask): JSONObject = JSONObject()
        .put("id", task.id)
        .put("title", task.title)
        .put("status", task.status.wire)
        .apply { task.ownerId?.let { put("ownerId", it) } }
        .put("createdAt", task.createdAt)
        .put("updatedAt", task.updatedAt)

    private fun decodeTask(json: JSONObject): GroupTask? {
        return try {
            val title = json.getString("title").trim()
            val status = GroupTaskStatus.fromWire(json.getString("status")) ?: return null
            if (title.isEmpty() || title.length > AgentGroupLimits.TASK_TITLE_MAX) return null
            GroupTask(
                id = json.getString("id"),
                title = title,
                status = status,
                ownerId = if (json.has("ownerId") && !json.isNull("ownerId")) json.getString("ownerId") else null,
                createdAt = json.getLong("createdAt"),
                updatedAt = json.getLong("updatedAt"),
            )
        } catch (_: Exception) {
            null
        }
    }

    private fun encodeBudget(budget: GroupBudget): JSONObject {
        val safe = budget.sanitized()
        return JSONObject().apply {
            safe.totalUsd?.let { put("totalUsd", it) }
            safe.dailyUsd?.let { put("dailyUsd", it) }
            safe.monthlyUsd?.let { put("monthlyUsd", it) }
            safe.totalTokens?.let { put("totalTokens", it) }
            safe.dailyTokens?.let { put("dailyTokens", it) }
            safe.monthlyTokens?.let { put("monthlyTokens", it) }
        }
    }

    private fun decodeBudget(json: JSONObject?): GroupBudget? {
        if (json == null) return GroupBudget()
        fun read(key: String): Double? {
            if (!json.has(key) || json.isNull(key)) return null
            val value = json.getDouble(key)
            return value.takeIf { it.isFinite() && it > 0.0 }
        }
        fun readLong(key: String): Long? {
            if (!json.has(key) || json.isNull(key)) return null
            val value = json.getLong(key)
            return value.takeIf { it > 0L }
        }
        return GroupBudget(
            read("totalUsd"), read("dailyUsd"), read("monthlyUsd"),
            readLong("totalTokens"), readLong("dailyTokens"), readLong("monthlyTokens"),
        )
    }

    /**
     * One message encoded as a single JSON object line for the append-only
     * transcript log. `JSONObject.toString` escapes newlines inside strings, so
     * the result is always one physical line.
     */
    fun encodeMessageLine(message: GroupMessage): String = encodeMessage(message).toString()

    fun decodeMessageLine(line: String): GroupMessage? = try {
        decodeMessage(JSONObject(line))
    } catch (_: Exception) {
        null
    }

    private fun encodeMessage(message: GroupMessage): JSONObject = JSONObject()
        .put("id", message.id)
        .put("round", message.round)
        .put("role", message.role)
        .apply { message.speakerId?.let { put("speakerId", it) } }
        .put("speakerName", message.speakerName)
        .put("text", message.text)
        .put("mentions", JSONArray(message.mentions))
        .put("costUsd", message.costUsd)
        .put("tokens", message.tokens)
        .put("modelLabel", message.modelLabel)
        .put("createdAt", message.createdAt)

    private fun decodeMessage(json: JSONObject): GroupMessage? {
        return try {
            val role = json.getString("role")
            if (role != GroupMessage.ROLE_USER && role != GroupMessage.ROLE_AGENT && role != GroupMessage.ROLE_SYSTEM) return null
            val mentionsJson = json.optJSONArray("mentions") ?: JSONArray()
            val mentions = ArrayList<String>(mentionsJson.length())
            for (i in 0 until mentionsJson.length()) mentions.add(mentionsJson.getString(i))
            val cost = json.optDouble("costUsd", 0.0).finiteNonNegative()
            GroupMessage(
                id = json.getString("id"),
                round = json.optInt("round", 0),
                role = role,
                speakerId = if (json.has("speakerId") && !json.isNull("speakerId")) json.getString("speakerId") else null,
                speakerName = json.optString("speakerName", ""),
                text = json.getString("text"),
                mentions = mentions,
                costUsd = cost,
                tokens = json.optInt("tokens", 0).coerceAtLeast(0),
                modelLabel = json.optString("modelLabel", ""),
                createdAt = json.getLong("createdAt"),
            )
        } catch (_: Exception) {
            null
        }
    }

    private fun Double.finiteNonNegative(): Double =
        if (isFinite() && this >= 0.0) this else 0.0
}
