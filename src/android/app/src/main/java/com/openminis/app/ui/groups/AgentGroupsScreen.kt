package com.openminis.app.ui.groups

import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.Groups
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import com.openminis.app.agent.groups.AgentGroup
import com.openminis.app.agent.groups.AgentGroupEngine
import com.openminis.app.agent.groups.AgentGroupLimits
import com.openminis.app.agent.groups.AgentGroupTemplates
import com.openminis.app.agent.groups.GroupBudget
import com.openminis.app.agent.groups.GroupMember
import com.openminis.app.agent.groups.GroupRoutingMode
import com.openminis.app.agent.groups.GroupStatus
import com.openminis.app.agent.groups.GroupTemplate
import com.openminis.app.data.model.SubAgentDefinition
import com.openminis.app.ui.components.SectionDesign
import com.openminis.app.ui.settings.SettingsScaffold
import java.util.Locale

internal fun formatGroupTokens(tokens: Long): String = when {
    tokens >= 1_000_000L -> String.format(Locale.US, "%.2fM", tokens / 1_000_000.0)
    tokens >= 1_000L -> String.format(Locale.US, "%.1fk", tokens / 1_000.0)
    else -> tokens.toString()
}

internal fun groupLeadName(group: AgentGroup, names: Map<String, String>): String? =
    AgentGroupEngine.leadId(group, names)?.let { names[it] ?: it }

private fun membersForTemplate(template: GroupTemplate, roster: List<SubAgentDefinition>): List<GroupMember> {
    if (roster.isEmpty()) return emptyList()
    val count = template.roles.size
        .coerceIn(AgentGroupLimits.MIN_MEMBERS, AgentGroupLimits.MAX_MEMBERS)
        .coerceAtMost(roster.size)
    return (0 until count).map { index ->
        GroupMember(
            agentId = roster[index].id,
            role = template.roles.getOrNull(index)?.role.orEmpty().take(AgentGroupLimits.ROLE_MAX),
        )
    }
}

@Composable
fun AgentGroupsScreen(
    onBack: () -> Unit,
    onOpen: (String) -> Unit,
) {
    val vm: AgentGroupsViewModel = viewModel()
    val state by vm.state.collectAsState()
    var showCreate by remember { mutableStateOf(false) }
    var pendingDelete by remember { mutableStateOf<AgentGroup?>(null) }
    val names = remember(state.roster) { state.roster.associate { it.id to it.name } }

    // Re-read on return from a room so a renamed group, new tokens or edited goal show here.
    LaunchedEffect(Unit) { vm.refresh() }

    SettingsScaffold(
        title = "Agent 群组",
        onBack = onBack,
        floatingActionButton = {
            FloatingActionButton(onClick = { showCreate = true }) {
                Icon(Icons.Filled.Add, contentDescription = "新建群组")
            }
        },
    ) {
        if (state.roster.size < AgentGroupLimits.MIN_MEMBERS) {
            Surface(
                color = MaterialTheme.colorScheme.secondaryContainer,
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
            ) {
                Text(
                    "至少需要 ${AgentGroupLimits.MIN_MEMBERS} 个子代理才能组建群组。请先到 设置 › 子代理 添加。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSecondaryContainer,
                    modifier = Modifier.padding(14.dp),
                )
            }
        }

        if (state.loading && state.groups.isEmpty()) {
            Box(
                modifier = Modifier.fillMaxWidth().padding(vertical = 48.dp),
                contentAlignment = Alignment.Center,
            ) {
                CircularProgressIndicator()
            }
        }

        if (state.groups.isEmpty() && !state.loading) {
            Column(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 28.dp, vertical = 48.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Icon(
                    Icons.Outlined.Groups,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(48.dp),
                )
                Text("还没有群组", style = MaterialTheme.typography.titleMedium)
                Text(
                    "让 2–6 个子代理组成一个群：共享群目标、备忘录、任务看板与对话，按 @ 交接或圆桌/主持人模式协作。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center,
                )
                TextButton(onClick = { showCreate = true }) { Text("新建群组") }
            }
        }

        state.groups.forEach { group ->
            GroupCard(
                group = group,
                names = names,
                onClick = { onOpen(group.id) },
                onDelete = { pendingDelete = group },
            )
        }
        Spacer(Modifier.height(80.dp))
    }

    if (showCreate) {
        CreateGroupDialog(
            vm = vm,
            roster = state.roster,
            onDismiss = { showCreate = false },
            onCreated = { id ->
                showCreate = false
                onOpen(id)
            },
        )
    }

    pendingDelete?.let { group ->
        AlertDialog(
            onDismissRequest = { pendingDelete = null },
            title = { Text("删除群组") },
            text = { Text("将删除「${group.name}」及其全部对话记录，且无法恢复。") },
            confirmButton = {
                TextButton(onClick = {
                    vm.deleteGroup(group.id)
                    pendingDelete = null
                }) { Text("删除", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = {
                TextButton(onClick = { pendingDelete = null }) { Text("取消") }
            },
        )
    }

    state.error?.let { message ->
        AlertDialog(
            onDismissRequest = vm::dismissError,
            title = { Text("操作失败") },
            text = { Text(message) },
            confirmButton = { TextButton(onClick = vm::dismissError) { Text("知道了") } },
        )
    }
}

@Composable
private fun GroupCard(
    group: AgentGroup,
    names: Map<String, String>,
    onClick: () -> Unit,
    onDelete: () -> Unit,
) {
    val statusColor = when (group.status) {
        GroupStatus.ACTIVE -> MaterialTheme.colorScheme.primary
        GroupStatus.PAUSED -> MaterialTheme.colorScheme.tertiary
        GroupStatus.DONE -> MaterialTheme.colorScheme.onSurfaceVariant
    }
    val lead = groupLeadName(group, names)
    val budgetText = buildString {
        val budget = group.budget.sanitized()
        budget.totalTokens?.let { append(" · 预算 ${formatGroupTokens(it)}") }
    }
    Surface(
        color = SectionDesign.cardColor(),
        shape = SectionDesign.CardShape,
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = SectionDesign.ScreenHorizontalPadding, vertical = 4.dp)
            .clickable(onClick = onClick),
    ) {
        Column(
            modifier = Modifier.padding(start = 16.dp, top = 12.dp, bottom = 12.dp, end = 6.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                GroupAvatarCluster(group.members, names, 32.dp, max = 3)
                Spacer(Modifier.size(10.dp))
                Text(
                    group.name,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                Surface(
                    color = statusColor.copy(alpha = 0.14f),
                    shape = RoundedCornerShape(8.dp),
                ) {
                    Text(
                        group.status.label,
                        style = MaterialTheme.typography.labelSmall,
                        color = statusColor,
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
                    )
                }
                IconButton(onClick = onDelete, modifier = Modifier.size(44.dp)) {
                    Icon(
                        Icons.Outlined.Delete,
                        contentDescription = "删除群组",
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(18.dp),
                    )
                }
            }
            if (group.goal.isNotBlank()) {
                Text(
                    group.goal,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Text(
                buildString {
                    append(group.routing.label)
                    append(" · ${group.members.size} 位成员")
                    if (lead != null) append(" · 主持：$lead")
                },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                "累计 ${formatGroupTokens(group.spentTotalTokens)} tokens$budgetText",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun CreateGroupDialog(
    vm: AgentGroupsViewModel,
    roster: List<SubAgentDefinition>,
    onDismiss: () -> Unit,
    onCreated: (String) -> Unit,
) {
    val initialTemplate = AgentGroupTemplates.FEATURE_WORK
    var template by remember { mutableStateOf<GroupTemplate?>(initialTemplate) }
    var name by remember { mutableStateOf(initialTemplate.title) }
    var goal by remember { mutableStateOf(initialTemplate.goal) }
    var memo by remember { mutableStateOf(initialTemplate.memo) }
    var routing by remember { mutableStateOf(GroupRoutingMode.MENTION) }
    var members by remember(roster) {
        mutableStateOf(membersForTemplate(template ?: initialTemplate, roster))
    }
    var leadId by remember { mutableStateOf(members.firstOrNull()?.agentId) }
    var errorText by remember { mutableStateOf<String?>(null) }
    val templateTitles = remember { AgentGroupTemplates.all.map { it.title }.toSet() }
    val templateGoals = remember { AgentGroupTemplates.all.map { it.goal }.toSet() }

    LaunchedEffect(members.map { it.agentId }) {
        if (leadId == null || members.none { it.agentId == leadId }) {
            leadId = members.firstOrNull()?.agentId
        }
    }

    fun applyTemplate(next: GroupTemplate?) {
        template = next
        errorText = null
        if (next != null) {
            name = next.title
            goal = next.goal
            memo = next.memo
            members = membersForTemplate(next, roster)
        } else {
            if (name in templateTitles) name = ""
            if (goal in templateGoals) goal = ""
        }
    }

    val canCreate = name.trim().isNotEmpty() && members.size in AgentGroupLimits.MIN_MEMBERS..AgentGroupLimits.MAX_MEMBERS
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("新建 Agent 群组") },
        text = {
            Column(
                modifier = Modifier.fillMaxWidth().heightIn(max = 520.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text("模板", style = MaterialTheme.typography.labelMedium)
                Row(
                    modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    AgentGroupTemplates.all.forEach { t ->
                        FilterChip(
                            selected = template?.id == t.id,
                            onClick = { applyTemplate(t) },
                            label = { Text(t.title) },
                        )
                    }
                    FilterChip(
                        selected = template == null,
                        onClick = { applyTemplate(null) },
                        label = { Text("自定义") },
                    )
                }
                if (template != null) {
                    Text(
                        template!!.description,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it.take(AgentGroupLimits.NAME_MAX) },
                    label = { Text("群组名称") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = goal,
                    onValueChange = { goal = it.take(AgentGroupLimits.GOAL_MAX) },
                    label = { Text("群目标（可选）") },
                    minLines = 2,
                    maxLines = 4,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = memo,
                    onValueChange = { memo = it.take(AgentGroupLimits.MEMO_MAX) },
                    label = { Text("群备忘录（可选，长期设定）") },
                    maxLines = 3,
                    modifier = Modifier.fillMaxWidth(),
                )
                Text("路由模式", style = MaterialTheme.typography.labelMedium)
                Row(
                    modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    GroupRoutingMode.entries.forEach { mode ->
                        FilterChip(
                            selected = routing == mode,
                            onClick = { routing = mode },
                            label = { Text(mode.label) },
                        )
                    }
                }
                Text("成员（${members.size}/${AgentGroupLimits.MAX_MEMBERS}）", style = MaterialTheme.typography.labelMedium)
                if (roster.size < AgentGroupLimits.MIN_MEMBERS) {
                    Text(
                        "可用子代理不足 ${AgentGroupLimits.MIN_MEMBERS} 个，请先在 设置 › 子代理 添加。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                } else {
                    Row(
                        modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        roster.forEach { def ->
                            val selected = members.any { it.agentId == def.id }
                            FilterChip(
                                selected = selected,
                                onClick = {
                                    errorText = null
                                    if (selected) {
                                        if (members.size <= AgentGroupLimits.MIN_MEMBERS) {
                                            errorText = "至少保留 ${AgentGroupLimits.MIN_MEMBERS} 名成员。"
                                        } else {
                                            members = members.filterNot { it.agentId == def.id }
                                        }
                                    } else {
                                        if (members.size >= AgentGroupLimits.MAX_MEMBERS) {
                                            errorText = "最多 ${AgentGroupLimits.MAX_MEMBERS} 名成员。"
                                        } else {
                                            val role = template?.roles?.getOrNull(members.size)?.role
                                                ?.take(AgentGroupLimits.ROLE_MAX).orEmpty()
                                            members = members + GroupMember(def.id, role)
                                        }
                                    }
                                },
                                label = { Text(def.name.take(18)) },
                            )
                        }
                    }
                }
                if (members.isNotEmpty()) {
                    Text("主持人", style = MaterialTheme.typography.labelMedium)
                    Row(
                        modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        members.forEach { member ->
                            val display = roster.firstOrNull { it.id == member.agentId }?.name ?: member.agentId
                            FilterChip(
                                selected = leadId == member.agentId,
                                onClick = { leadId = member.agentId },
                                label = { Text(display.take(18)) },
                            )
                        }
                    }
                }
                Text(
                    "群成员为纯文本协作（不调用工具）；有副作用的操作仍在主对话中由你确认后执行。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                errorText?.let {
                    Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                }
            }
        },
        confirmButton = {
            TextButton(
                enabled = canCreate,
                onClick = {
                    errorText = null
                    vm.createGroup(
                        name = name,
                        goal = goal,
                        memo = memo,
                        routing = routing,
                        leadId = leadId,
                        members = members,
                        handoffLimit = AgentGroupLimits.DEFAULT_HANDOFFS,
                        budget = GroupBudget(),
                    ) { id, err ->
                        if (id != null) onCreated(id) else errorText = err ?: "创建失败。"
                    }
                },
            ) { Text("创建") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("取消") }
        },
    )
}
