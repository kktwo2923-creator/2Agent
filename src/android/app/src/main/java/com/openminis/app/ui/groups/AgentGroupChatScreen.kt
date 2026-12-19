package com.openminis.app.ui.groups

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.Flag
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.draw.clip
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.viewmodel.compose.viewModel
import com.openminis.app.agent.groups.AgentGroup
import com.openminis.app.agent.groups.AgentGroupEngine
import com.openminis.app.agent.groups.AgentGroupLimits
import com.openminis.app.agent.groups.GroupBudget
import com.openminis.app.agent.groups.GroupMember
import com.openminis.app.agent.groups.GroupMessage
import com.openminis.app.agent.groups.GroupRoutingMode
import com.openminis.app.agent.groups.GroupStatus
import com.openminis.app.agent.groups.GroupTaskStatus
import com.openminis.app.data.model.SubAgentDefinition
import com.openminis.app.ui.components.glassTopBarColors
import com.openminis.app.ui.theme.ChatColors
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.roundToInt

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AgentGroupChatScreen(
    groupId: String,
    onBack: () -> Unit,
) {
    val vm: AgentGroupChatViewModel = viewModel()
    val state by vm.state.collectAsState()
    var showSettings by remember { mutableStateOf(false) }
    var showTasks by remember { mutableStateOf(false) }
    var showLeaveConfirm by remember { mutableStateOf(false) }
    var draft by rememberSaveable { mutableStateOf("") }

    LaunchedEffect(groupId) { vm.open(groupId) }

    // Leaving while a round is running would silently cancel it (and spend the
    // partial call), so the system back gesture asks first.
    BackHandler(enabled = state.running) { showLeaveConfirm = true }

    val group = state.group
    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        topBar = {
            TopAppBar(
                title = {
                    // Single-line title + one state pill (Grok-Bot style header): a
                    // two-line title in the 64dp bar was clipped on narrow screens
                    // once three action icons squeezed it.
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            group?.name ?: "Agent 群组",
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold,
                            modifier = Modifier.weight(1f, fill = false),
                        )
                        if (group != null) {
                            Spacer(Modifier.size(8.dp))
                            RoomStatePill(
                                group = group,
                                running = state.running,
                                speakerName = state.streamingSpeakerName,
                            )
                        }
                    }
                },
                navigationIcon = {
                    IconButton(onClick = {
                        if (state.running) showLeaveConfirm = true else onBack()
                    }) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "返回")
                    }
                },
                actions = {
                    if (group != null) {
                        if (group.status == GroupStatus.ACTIVE) {
                            IconButton(onClick = { vm.pause() }) {
                                Icon(Icons.Filled.Pause, contentDescription = "暂停群组")
                            }
                        } else {
                            IconButton(onClick = { vm.setStatus(GroupStatus.ACTIVE) }) {
                                Icon(Icons.Filled.PlayArrow, contentDescription = "恢复群组")
                            }
                        }
                        IconButton(onClick = { showTasks = true }) {
                            Icon(Icons.Outlined.CheckCircle, contentDescription = "任务看板")
                        }
                        IconButton(onClick = { showSettings = true }) {
                            Icon(Icons.Outlined.Settings, contentDescription = "群组设置")
                        }
                    }
                },
                colors = glassTopBarColors(),
            )
        },
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .imePadding(),
        ) {
            if (group != null) {
                GroupSummaryBar(
                    group = group,
                    names = state.rosterNames,
                    onClick = { showSettings = true },
                )
            }
            // Orca/Mira-style "needs you" banner: a paused room waits on a person,
            // so put the way back right above the transcript instead of only in
            // the top bar's icon row.
            if (group != null && group.status == GroupStatus.PAUSED) {
                Surface(
                    color = MaterialTheme.colorScheme.tertiaryContainer,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Row(
                        modifier = Modifier.padding(start = 14.dp, end = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            "群组已暂停 · 待你恢复后继续",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onTertiaryContainer,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                        TextButton(onClick = { vm.setStatus(GroupStatus.ACTIVE) }) { Text("恢复") }
                    }
                }
            }
            Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
                when {
                    state.loading -> Text(
                        "加载中…",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.align(Alignment.Center),
                    )
                    group == null -> Text(
                        "群组不存在或已被删除。",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.align(Alignment.Center),
                    )
                    else -> {
                        val streaming = state.streamingSpeakerId != null
                        val itemCount = state.messages.size + if (streaming) 1 else 0
                        val listState = rememberLazyListState()
                        LaunchedEffect(itemCount) {
                            if (itemCount > 0) {
                                // Follow new messages only while the reader is at the bottom;
                                // scrolling up to read history must not be yanked back.
                                val lastVisible = listState.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: -1
                                if (lastVisible == -1 || lastVisible >= itemCount - 2) {
                                    runCatching { listState.scrollToItem(itemCount - 1) }
                                }
                            }
                        }
                        val streamScrollTick = state.streamingText.length / 200
                        LaunchedEffect(streamScrollTick) {
                            if (streaming && itemCount > 0) {
                                val lastVisible = listState.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: -1
                                // Follow a growing reply only while the reader is at the bottom.
                                if (lastVisible >= itemCount - 2) {
                                    runCatching { listState.scrollToItem(itemCount - 1) }
                                }
                            }
                        }
                        if (itemCount == 0) {
                            Column(
                                modifier = Modifier.fillMaxWidth().padding(28.dp).align(Alignment.Center),
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                Icon(
                                    Icons.Outlined.Flag,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.size(36.dp),
                                )
                                Text("开始群聊", style = MaterialTheme.typography.titleMedium)
                                Text(
                                    "发送消息即可开始一轮协作；用 @成员名 指定发言人，或以 @everyone 让全员参与（受交接次数上限约束）。",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    textAlign = TextAlign.Center,
                                )
                                Row(
                                    modifier = Modifier.horizontalScroll(rememberScrollState()),
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    FilterChip(
                                        selected = false,
                                        onClick = { draft = "请主持人先拆解任务并分配" },
                                        label = { Text("让主持人拆解") },
                                    )
                                    FilterChip(
                                        selected = false,
                                        onClick = { draft = "@everyone 请各自给出结论" },
                                        label = { Text("全员给结论") },
                                    )
                                }
                            }
                        } else {
                            LazyColumn(
                                state = listState,
                                modifier = Modifier.fillMaxSize(),
                                contentPadding = PaddingValues(horizontal = 14.dp, vertical = 10.dp),
                                verticalArrangement = Arrangement.spacedBy(10.dp),
                            ) {
                                itemsIndexed(state.messages, key = { _, message -> message.id }) { index, message ->
                                    val previous = state.messages.getOrNull(index - 1)
                                    val roundChanged = previous == null || previous.round != message.round
                                    if (roundChanged && message.round > 0) {
                                        RoundDivider(message.round)
                                    }
                                    GroupMessageBubble(
                                        message = message,
                                        group = group,
                                        names = state.rosterNames,
                                        // Same speaker, same round, back to back: the header was just shown.
                                        grouped = !roundChanged &&
                                            previous?.role == GroupMessage.ROLE_AGENT &&
                                            message.role == GroupMessage.ROLE_AGENT &&
                                            previous.speakerId == message.speakerId,
                                    )
                                }
                                if (streaming) {
                                    item(key = "streaming") {
                                        StreamingBubble(
                                            speakerId = state.streamingSpeakerId,
                                            speakerName = state.streamingSpeakerName,
                                            text = state.streamingText,
                                            group = group,
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
            state.notice?.let { notice ->
                Surface(
                    color = MaterialTheme.colorScheme.secondaryContainer,
                    shape = RoundedCornerShape(10.dp),
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp),
                ) {
                    Row(
                        modifier = Modifier.padding(start = 12.dp, end = 4.dp, top = 6.dp, bottom = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            notice,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSecondaryContainer,
                            modifier = Modifier.weight(1f),
                        )
                        IconButton(onClick = vm::dismissNotice, modifier = Modifier.size(40.dp)) {
                            Icon(
                                Icons.Filled.Close,
                                contentDescription = "关闭提示",
                                tint = MaterialTheme.colorScheme.onSecondaryContainer,
                                modifier = Modifier.size(18.dp),
                            )
                        }
                    }
                }
            }
            if (group != null) {
                GroupComposer(
                    running = state.running,
                    enabled = group.status == GroupStatus.ACTIVE,
                    draft = draft,
                    onDraftChange = { draft = it },
                    members = group.members,
                    names = state.rosterNames,
                    leadName = groupLeadName(group, state.rosterNames),
                    queued = state.queued,
                    onClearQueue = vm::clearQueue,
                    onSend = {
                        if (vm.send(draft)) draft = ""
                    },
                    onStop = vm::stop,
                )
            }
        }
    }

    if (showSettings && group != null) {
        GroupSettingsDialog(
            group = group,
            roster = state.roster,
            modelGroups = state.modelGroups,
            onDismiss = { showSettings = false },
            onSave = { name, goal, memo, routing, leadId, members, handoff, budget, onDone ->
                vm.updateGroup(
                    name = name,
                    goal = goal,
                    memo = memo,
                    routing = routing,
                    leadId = leadId,
                    members = members,
                    handoffLimit = handoff,
                    budget = budget,
                ) { error ->
                    if (error == null) showSettings = false
                    onDone(error)
                }
            },
        )
    }

    if (showLeaveConfirm) {
        AlertDialog(
            onDismissRequest = { showLeaveConfirm = false },
            title = { Text("离开群组？") },
            text = { Text("本轮仍在进行，离开会立即停止当前回合，已产生的用量会照常记录。") },
            confirmButton = {
                TextButton(onClick = {
                    showLeaveConfirm = false
                    vm.stop()
                    onBack()
                }) { Text("停止并离开", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = {
                TextButton(onClick = { showLeaveConfirm = false }) { Text("继续等待") }
            },
        )
    }

    if (showTasks && group != null) {
        GroupTaskBoardDialog(
            group = group,
            names = state.rosterNames,
            onDismiss = { showTasks = false },
            onAdd = vm::addTask,
            onCycle = vm::cycleTask,
            onRemove = vm::removeTask,
        )
    }
}

@Composable
private fun RoomStatePill(group: AgentGroup, running: Boolean, speakerName: String) {
    val (text, color) = when {
        running && speakerName.isNotBlank() -> "${speakerName.take(8)} 发言中" to MaterialTheme.colorScheme.primary
        running -> "进行中" to MaterialTheme.colorScheme.primary
        group.status == GroupStatus.PAUSED -> group.status.label to MaterialTheme.colorScheme.tertiary
        else -> group.status.label to MaterialTheme.colorScheme.onSurfaceVariant
    }
    Surface(
        color = color.copy(alpha = 0.12f),
        shape = RoundedCornerShape(50),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                modifier = Modifier.size(6.dp).clip(CircleShape).background(color),
            )
            Spacer(Modifier.size(4.dp))
            // Dot carries the state colour; text stays on the normal surface ink so
            // the 11sp label keeps readable contrast on the 12% tint.
            Text(
                text,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
            )
        }
    }
}

@Composable
private fun GroupSummaryBar(
    group: AgentGroup,
    names: Map<String, String>,
    onClick: () -> Unit,
) {
    val done = group.tasks.count { it.status == GroupTaskStatus.DONE }
    val budget = group.budget.sanitized()
    val usageText = buildString {
        append("${group.routing.label} · ${group.members.size} 人 · 任务 $done/${group.tasks.size} · ")
        append(formatGroupTokens(group.spentTotalTokens))
        when {
            budget.totalTokens != null -> append("/${formatGroupTokens(budget.totalTokens)}")
            budget.dailyTokens != null ->
                append("（今日 ${formatGroupTokens(group.spentTodayTokens)}/${formatGroupTokens(budget.dailyTokens)}）")
        }
        append(" tokens")
    }
    // One compact strip instead of a four-line block: the transcript is the room's
    // content, and the seat avatars already identify the members.
    Surface(
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        modifier = Modifier.fillMaxWidth().clickable(onClick = onClick),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            GroupAvatarCluster(group.members, names, 28.dp, ringColor = MaterialTheme.colorScheme.surfaceContainerLow)
            Spacer(Modifier.size(10.dp))
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
                Text(
                    group.goal.ifBlank { "未设置群目标（点击设置）" },
                    style = MaterialTheme.typography.bodySmall,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    usageText,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Icon(
                Icons.Outlined.Flag,
                contentDescription = "群目标与用量",
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(18.dp),
            )
        }
    }
}

@Composable
private fun RoundDivider(round: Int) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.Center,
    ) {
        Surface(
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
            shape = RoundedCornerShape(10.dp),
        ) {
            Text(
                "第 $round 轮",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
            )
        }
    }
}

private fun messageClock(epochMs: Long): String =
    if (epochMs <= 0L) "" else SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date(epochMs))

private val AVATAR_EMOJIS = listOf("", "🧠", "🛠️", "🔍", "🧪", "📝", "🎨", "🧭", "⚖️", "🚀")

// Dark, saturated fills with white glyphs: each pair stays readable at 22–32dp.
private val AVATAR_COLORS = listOf(
    Color(0xFF2F6FED), Color(0xFF8E44AD), Color(0xFF0F766E), Color(0xFFC2410C),
    Color(0xFFBE185D), Color(0xFFB45309), Color(0xFF1D4ED8), Color(0xFF047857),
)

private fun avatarColor(id: String): Color =
    AVATAR_COLORS[Math.floorMod(id.hashCode(), AVATAR_COLORS.size)]

private fun avatarInitials(name: String): String {
    val trimmed = name.trim()
    if (trimmed.isEmpty()) return "?"
    val firstCodePoint = trimmed.codePointAt(0)
    if (firstCodePoint >= 128) return String(Character.toChars(firstCodePoint))
    val words = trimmed.split(Regex("\\s+")).filter { it.isNotBlank() }
    return if (words.size >= 2) "${words[0].first()}${words[1].first()}".uppercase()
    else trimmed.take(2).uppercase()
}

private fun nextAvatar(current: String): String {
    val index = AVATAR_EMOJIS.indexOf(current)
    return AVATAR_EMOJIS[(index + 1) % AVATAR_EMOJIS.size]
}

/** Grok-Bot style seat avatar: an emoji when the user picked one, else generated initials. */
@Composable
internal fun GroupAvatar(member: GroupMember?, name: String, size: Dp) {
    val avatar = member?.avatar.orEmpty()
    Box(
        modifier = Modifier.size(size).clip(CircleShape).background(avatarColor(member?.agentId ?: name)),
        contentAlignment = Alignment.Center,
    ) {
        if (avatar.isNotBlank()) {
            Text(avatar, fontSize = (size.value * 0.55f).sp)
        } else {
            Text(
                avatarInitials(name),
                color = Color.White,
                style = MaterialTheme.typography.labelSmall,
                fontWeight = FontWeight.SemiBold,
            )
        }
    }
}

private fun mentionRegex(names: List<String>): Regex? {
    val tokens = (names.filter { it.isNotBlank() } + listOf("everyone", "all"))
        .distinct()
        .sortedByDescending { it.length }
        .map { Regex.escape(it) }
    if (tokens.isEmpty()) return null
    return Regex("(?<![A-Za-z0-9_])@(?:" + tokens.joinToString("|") + ")(?![A-Za-z0-9_])", RegexOption.IGNORE_CASE)
}

/** Highlights @member / @everyone tokens with a link colour so mentions read as mentions. */
private fun highlightMentions(
    text: String,
    names: List<String>,
    color: Color,
    underline: Boolean,
): AnnotatedString {
    val regex = mentionRegex(names) ?: return AnnotatedString(text)
    return buildAnnotatedString {
        append(text)
        regex.findAll(text).forEach { match ->
            addStyle(
                SpanStyle(
                    color = color,
                    fontWeight = FontWeight.Medium,
                    textDecoration = if (underline) TextDecoration.Underline else null,
                ),
                match.range.first,
                match.range.last + 1,
            )
        }
    }
}

@Composable
private fun GroupMessageBubble(
    message: GroupMessage,
    group: AgentGroup,
    names: Map<String, String>,
    grouped: Boolean = false,
) {
    when (message.role) {
        GroupMessage.ROLE_USER -> {
            Column(
                modifier = Modifier.fillMaxWidth(),
                horizontalAlignment = Alignment.End,
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Surface(
                    color = MaterialTheme.colorScheme.primary,
                    contentColor = MaterialTheme.colorScheme.onPrimary,
                    shape = RoundedCornerShape(18.dp, 18.dp, 4.dp, 18.dp),
                ) {
                    SelectionContainer {
                        Text(
                            // The user's bubble is already blue, so a blue mention would be
                            // unreadable there; white + underline keeps it distinguishable.
                            highlightMentions(
                                message.text,
                                group.members.mapNotNull { names[it.agentId] },
                                MaterialTheme.colorScheme.onPrimary,
                                underline = true,
                            ),
                            style = MaterialTheme.typography.bodyMedium,
                            modifier = Modifier.widthIn(max = 420.dp).padding(horizontal = 14.dp, vertical = 10.dp),
                        )
                    }
                }
                Text(
                    messageClock(message.createdAt),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        GroupMessage.ROLE_AGENT -> {
            val name = message.speakerName.ifBlank {
                message.speakerId?.let { names[it] ?: it } ?: "成员"
            }
            val member = group.members.firstOrNull { it.agentId == message.speakerId }
            val role = member?.role.orEmpty()
            val mentionNames = group.members.mapNotNull { names[it.agentId] }
            // Avatar gutter + content column, the messenger layout: a continuation of the
            // same speaker keeps the gutter empty so a burst reads as one turn.
            Row(modifier = Modifier.fillMaxWidth()) {
                Box(modifier = Modifier.size(36.dp), contentAlignment = Alignment.TopCenter) {
                    if (!grouped) GroupAvatar(member, name, 32.dp)
                }
                Spacer(Modifier.size(8.dp))
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(3.dp),
                ) {
                    if (!grouped) {
                        // One meta line like the reference chat UI: name, then the
                        // quiet role/model tag, then the clock pinned to the end.
                        val tag = listOfNotNull(
                            role.takeIf { it.isNotBlank() },
                            message.modelLabel.takeIf { it.isNotBlank() },
                        ).joinToString(" · ")
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                name,
                                style = MaterialTheme.typography.labelLarge,
                                color = MaterialTheme.colorScheme.primary,
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f, fill = false),
                            )
                            if (tag.isNotEmpty()) {
                                Spacer(Modifier.size(6.dp))
                                Text(
                                    tag,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f),
                                )
                            } else {
                                Spacer(Modifier.weight(1f))
                            }
                            Text(
                                messageClock(message.createdAt),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(start = 6.dp),
                            )
                        }
                    }
                    Surface(
                        color = MaterialTheme.colorScheme.surfaceContainerLow,
                        shape = if (grouped) RoundedCornerShape(16.dp)
                        else RoundedCornerShape(4.dp, 16.dp, 16.dp, 16.dp),
                    ) {
                        SelectionContainer {
                            Text(
                                highlightMentions(message.text, mentionNames, ChatColors.link, underline = false),
                                style = MaterialTheme.typography.bodyMedium,
                                modifier = Modifier.widthIn(max = 460.dp).padding(horizontal = 14.dp, vertical = 10.dp),
                            )
                        }
                    }
                    if (message.tokens > 0 || message.costUsd > 0.0) {
                        Text(
                            buildString {
                                if (message.tokens > 0) append("${message.tokens} tokens")
                                if (message.costUsd > 0.0) {
                                    if (isNotEmpty()) append(" · ")
                                    append(String.format(java.util.Locale.US, "$%.4f", message.costUsd))
                                }
                            },
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(start = 4.dp),
                        )
                    }
                }
            }
        }
        else -> {
            Box(modifier = Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                Surface(
                    color = MaterialTheme.colorScheme.surfaceContainerHigh,
                    shape = RoundedCornerShape(10.dp),
                ) {
                    Text(
                        message.text,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.Center,
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                    )
                }
            }
        }
    }
}

@Composable
private fun StreamingBubble(
    speakerId: String?,
    speakerName: String,
    text: String,
    group: AgentGroup,
) {
    val member = group.members.firstOrNull { it.agentId == speakerId }
    val role = member?.role.orEmpty()
    val name = speakerName.ifBlank { "成员" }
    Row(modifier = Modifier.fillMaxWidth()) {
        Box(modifier = Modifier.size(36.dp), contentAlignment = Alignment.TopCenter) {
            GroupAvatar(member, name, 32.dp)
        }
        Spacer(Modifier.size(8.dp))
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(3.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    name,
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.primary,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
                if (role.isNotBlank()) {
                    Spacer(Modifier.size(6.dp))
                    Text(
                        role,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                } else {
                    Spacer(Modifier.weight(1f))
                }
                Text(
                    "正在发言…",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.padding(start = 6.dp),
                )
            }
            Surface(
                color = MaterialTheme.colorScheme.surfaceContainerLow,
                shape = RoundedCornerShape(4.dp, 16.dp, 16.dp, 16.dp),
            ) {
                Text(
                    if (text.isEmpty()) "正在思考…" else "$text▍",
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.widthIn(max = 460.dp).padding(horizontal = 14.dp, vertical = 10.dp),
                )
            }
        }
    }
}

@Composable
private fun GroupComposer(
    running: Boolean,
    enabled: Boolean,
    draft: String,
    onDraftChange: (String) -> Unit,
    members: List<GroupMember>,
    names: Map<String, String>,
    leadName: String?,
    queued: List<String>,
    onClearQueue: () -> Unit,
    onSend: (String) -> Unit,
    onStop: () -> Unit,
) {
    Surface(color = MaterialTheme.colorScheme.surfaceContainerLow) {
        Column(modifier = Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 8.dp)) {
            // Mira-style queue strip: messages sent mid-round wait here and are
            // picked up automatically when the running round finishes.
            if (queued.isNotEmpty()) {
                Surface(
                    color = MaterialTheme.colorScheme.secondaryContainer,
                    shape = RoundedCornerShape(10.dp),
                    modifier = Modifier.fillMaxWidth().padding(bottom = 6.dp),
                ) {
                    Row(
                        modifier = Modifier.padding(start = 10.dp, end = 2.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            "待发送 ${queued.size} 条：${queued.first().replace('\n', ' ').take(30)}",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSecondaryContainer,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                        TextButton(onClick = onClearQueue) { Text("清空", style = MaterialTheme.typography.labelSmall) }
                    }
                }
            }
            // One tap inserts the exact mention the router matches on, so the user
            // never has to remember or mistype a member name.
            if (enabled && members.isNotEmpty()) {
                Row(
                    modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    members.forEach { member ->
                        val name = names[member.agentId] ?: member.agentId
                        FilterChip(
                            selected = false,
                            onClick = { onDraftChange(appendMention(draft, name)) },
                            label = {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    GroupAvatar(member, name, 18.dp)
                                    Spacer(Modifier.size(4.dp))
                                    Text("@$name", maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    if (name == leadName) {
                                        Text(
                                            " 主持",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                    }
                                }
                            },
                        )
                    }
                }
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.Bottom,
            ) {
                OutlinedTextField(
                    value = draft,
                    onValueChange = { if (it.length <= AgentGroupChatViewModel.MAX_MESSAGE_INPUT) onDraftChange(it) },
                    modifier = Modifier.weight(1f),
                    enabled = enabled,
                    placeholder = {
                        Text(
                            when {
                                !enabled -> "群组已暂停，恢复后可发送"
                                running -> "本轮进行中，发送会加入队列…"
                                else -> "发送消息，@成员名 指定交接…"
                            },
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    },
                    maxLines = 4,
                )
                if (running) {
                    IconButton(onClick = onStop, modifier = Modifier.size(48.dp)) {
                        Icon(Icons.Filled.Stop, contentDescription = "停止本轮", tint = MaterialTheme.colorScheme.error)
                    }
                    if (enabled && draft.isNotBlank()) {
                        IconButton(onClick = { onSend(draft) }, modifier = Modifier.size(48.dp)) {
                            Icon(
                                Icons.AutoMirrored.Filled.Send,
                                contentDescription = "加入发送队列",
                                tint = MaterialTheme.colorScheme.primary,
                            )
                        }
                    }
                } else {
                    IconButton(
                        onClick = { if (enabled && draft.isNotBlank()) onSend(draft) },
                        enabled = enabled && draft.isNotBlank(),
                        modifier = Modifier.size(48.dp),
                    ) {
                        Icon(
                            Icons.AutoMirrored.Filled.Send,
                            contentDescription = "发送",
                            tint = if (enabled && draft.isNotBlank()) MaterialTheme.colorScheme.primary
                            else MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
        }
    }
}

private fun appendMention(draft: String, name: String): String {
    val separator = if (draft.isEmpty() || draft.endsWith(" ")) "" else " "
    return (draft + separator + "@" + name + " ").take(AgentGroupChatViewModel.MAX_MESSAGE_INPUT)
}

private fun parseTokenLimit(text: String): Pair<Long?, Boolean> {
    val clean = text.trim().replace(",", "")
    if (clean.isEmpty()) return null to true
    val value = clean.toLongOrNull() ?: return null to false
    return value.takeIf { it > 0L } to (value > 0L)
}

@Composable
private fun GroupSettingsDialog(
    group: AgentGroup,
    roster: List<SubAgentDefinition>,
    modelGroups: List<Pair<String, String>>,
    onDismiss: () -> Unit,
    onSave: (
        name: String,
        goal: String,
        memo: String,
        routing: GroupRoutingMode,
        leadId: String?,
        members: List<GroupMember>,
        handoffLimit: Int,
        budget: GroupBudget,
        onDone: (String?) -> Unit,
    ) -> Unit,
) {
    var name by remember(group.id) { mutableStateOf(group.name) }
    var goal by remember(group.id) { mutableStateOf(group.goal) }
    var memo by remember(group.id) { mutableStateOf(group.memo) }
    var routing by remember(group.id) { mutableStateOf(group.routing) }
    var handoff by remember(group.id) { mutableStateOf(group.handoffLimit) }
    var budgetTotal by remember(group.id) { mutableStateOf(group.budget.totalTokens?.toString().orEmpty()) }
    var budgetDaily by remember(group.id) { mutableStateOf(group.budget.dailyTokens?.toString().orEmpty()) }
    var budgetMonthly by remember(group.id) { mutableStateOf(group.budget.monthlyTokens?.toString().orEmpty()) }
    var members by remember(group.id) { mutableStateOf(group.members) }
    var leadId by remember(group.id) { mutableStateOf(group.leadId ?: group.members.firstOrNull()?.agentId) }
    var errorText by remember(group.id) { mutableStateOf<String?>(null) }
    var expandedMemberId by remember(group.id) { mutableStateOf<String?>(null) }

    val candidates = remember(group.id, roster) {
        val online = roster.map { it.id to it.name }
        val missing = group.members
            .filter { member -> roster.none { it.id == member.agentId } }
            .map { member -> member.agentId to "已删除(${member.agentId.take(8)})" }
        online + missing
    }

    LaunchedEffect(members.map { it.agentId }) {
        if (leadId == null || members.none { it.agentId == leadId }) {
            leadId = members.firstOrNull()?.agentId
        }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("群组设置") },
        text = {
            Column(
                modifier = Modifier.fillMaxWidth().heightIn(max = 520.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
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
                    label = { Text("群目标") },
                    minLines = 2,
                    maxLines = 4,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = memo,
                    onValueChange = { memo = it.take(AgentGroupLimits.MEMO_MAX) },
                    label = { Text("群备忘录（长期设定）") },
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

                Text("最多 @ 交接次数：$handoff", style = MaterialTheme.typography.labelMedium)
                Slider(
                    value = handoff.toFloat(),
                    onValueChange = { handoff = it.roundToInt().coerceIn(0, AgentGroupLimits.MAX_HANDOFFS) },
                    valueRange = 0f..AgentGroupLimits.MAX_HANDOFFS.toFloat(),
                    steps = AgentGroupLimits.MAX_HANDOFFS - 1,
                )

                Text("Token 预算（留空 = 不限制）", style = MaterialTheme.typography.labelMedium)
                OutlinedTextField(
                    value = budgetTotal,
                    onValueChange = { budgetTotal = it.filter { ch -> ch.isDigit() }.take(12) },
                    label = { Text("总 token 上限") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = budgetDaily,
                    onValueChange = { budgetDaily = it.filter { ch -> ch.isDigit() }.take(12) },
                    label = { Text("每日 token 上限") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = budgetMonthly,
                    onValueChange = { budgetMonthly = it.filter { ch -> ch.isDigit() }.take(12) },
                    label = { Text("每月 token 上限") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    modifier = Modifier.fillMaxWidth(),
                )

                Text("成员（${members.size}/${AgentGroupLimits.MAX_MEMBERS}）", style = MaterialTheme.typography.labelMedium)
                Row(
                    modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    candidates.forEach { (agentId, label) ->
                        val selected = members.any { it.agentId == agentId }
                        FilterChip(
                            selected = selected,
                            onClick = {
                                errorText = null
                                if (selected) {
                                    if (members.size <= AgentGroupLimits.MIN_MEMBERS) {
                                        errorText = "至少保留 ${AgentGroupLimits.MIN_MEMBERS} 名成员。"
                                    } else {
                                        members = members.filterNot { it.agentId == agentId }
                                    }
                                } else {
                                    if (members.size >= AgentGroupLimits.MAX_MEMBERS) {
                                        errorText = "最多 ${AgentGroupLimits.MAX_MEMBERS} 名成员。"
                                    } else {
                                        members = members + GroupMember(agentId)
                                    }
                                }
                            },
                            label = { Text(label.take(18)) },
                        )
                    }
                }
                if (members.isNotEmpty()) {
                    Text("成员头像与模型", style = MaterialTheme.typography.labelMedium)
                    members.forEach { member ->
                        val label = candidates.firstOrNull { it.first == member.agentId }?.second ?: member.agentId
                        val modelName = member.modelGroupId?.let { id ->
                            modelGroups.firstOrNull { it.first == id }?.second ?: "模型组不可用，请重选"
                        } ?: "跟随子代理"
                        Surface(
                            color = MaterialTheme.colorScheme.surfaceContainerLow,
                            shape = RoundedCornerShape(10.dp),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Row(
                                modifier = Modifier.padding(start = 8.dp, end = 4.dp, top = 6.dp, bottom = 6.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Box(
                                    modifier = Modifier.size(44.dp).clickable {
                                        members = members.map {
                                            if (it.agentId == member.agentId) it.copy(avatar = nextAvatar(it.avatar)) else it
                                        }
                                    },
                                    contentAlignment = Alignment.Center,
                                ) {
                                    GroupAvatar(member, label, 32.dp)
                                }
                                Spacer(Modifier.size(8.dp))
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(label, style = MaterialTheme.typography.bodyMedium)
                                    Text(
                                        member.role.ifBlank { "未设置职责" },
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                                Box {
                                    TextButton(
                                        onClick = { expandedMemberId = member.agentId },
                                        modifier = Modifier.widthIn(max = 150.dp),
                                    ) {
                                        Text(modelName, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    }
                                    DropdownMenu(
                                        expanded = expandedMemberId == member.agentId,
                                        onDismissRequest = { expandedMemberId = null },
                                    ) {
                                        DropdownMenuItem(
                                            text = { Text("跟随子代理设置") },
                                            onClick = {
                                                members = members.map {
                                                    if (it.agentId == member.agentId) it.copy(modelGroupId = null) else it
                                                }
                                                expandedMemberId = null
                                            },
                                        )
                                        modelGroups.forEach { (groupId, groupName) ->
                                            DropdownMenuItem(
                                                text = { Text(groupName) },
                                                onClick = {
                                                    members = members.map {
                                                        if (it.agentId == member.agentId) it.copy(modelGroupId = groupId) else it
                                                    }
                                                    expandedMemberId = null
                                                },
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                    Text("点头像切换 emoji；仅列出可用文本模型组。指定组失效时会停止发送。", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Text("主持人", style = MaterialTheme.typography.labelMedium)
                    Row(
                        modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        members.forEach { member ->
                            val label = candidates.firstOrNull { it.first == member.agentId }?.second ?: member.agentId
                            FilterChip(
                                selected = leadId == member.agentId,
                                onClick = { leadId = member.agentId },
                                label = { Text(label.take(18)) },
                            )
                        }
                    }
                }
                errorText?.let {
                    Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                }
            }
        },
        confirmButton = {
            TextButton(onClick = {
                val (total, totalOk) = parseTokenLimit(budgetTotal)
                val (daily, dailyOk) = parseTokenLimit(budgetDaily)
                val (monthly, monthlyOk) = parseTokenLimit(budgetMonthly)
                if (!totalOk || !dailyOk || !monthlyOk) {
                    errorText = "Token 上限须为正整数或留空。"
                } else {
                    errorText = null
                    onSave(
                        name,
                        goal,
                        memo,
                        routing,
                        leadId,
                        members,
                        handoff,
                        group.budget.copy(totalTokens = total, dailyTokens = daily, monthlyTokens = monthly),
                    ) { error ->
                        if (error != null) errorText = error
                    }
                }
            }) { Text("保存") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("取消") }
        },
    )
}

@Composable
private fun GroupTaskBoardDialog(
    group: AgentGroup,
    names: Map<String, String>,
    onDismiss: () -> Unit,
    onAdd: (String) -> Unit,
    onCycle: (String) -> Unit,
    onRemove: (String) -> Unit,
) {
    var draft by rememberSaveable { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("任务看板") },
        text = {
            Column(
                modifier = Modifier.fillMaxWidth().heightIn(max = 480.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    OutlinedTextField(
                        value = draft,
                        onValueChange = { draft = it.take(AgentGroupLimits.TASK_TITLE_MAX) },
                        modifier = Modifier.weight(1f),
                        placeholder = { Text("新任务标题") },
                        singleLine = true,
                    )
                    TextButton(
                        enabled = draft.trim().isNotEmpty() && group.tasks.size < AgentGroupLimits.MAX_TASKS,
                        onClick = {
                            onAdd(draft)
                            draft = ""
                        },
                    ) { Text("添加") }
                }
                Text(
                    "任务 ${group.tasks.size}/${AgentGroupLimits.MAX_TASKS} · 点击任务切换 待办 → 进行中 → 已完成",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (group.tasks.isEmpty()) {
                    Text(
                        "暂无任务。任务看板会随每轮提示注入给所有成员，点击任务可切换 待办 → 进行中 → 已完成。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                } else {
                    group.tasks.forEach { task ->
                        val color = when (task.status) {
                            GroupTaskStatus.TODO -> MaterialTheme.colorScheme.onSurfaceVariant
                            GroupTaskStatus.DOING -> MaterialTheme.colorScheme.primary
                            GroupTaskStatus.DONE -> MaterialTheme.colorScheme.tertiary
                        }
                        Surface(
                            color = MaterialTheme.colorScheme.surfaceContainerLow,
                            shape = RoundedCornerShape(10.dp),
                            modifier = Modifier.fillMaxWidth().clickable { onCycle(task.id) },
                        ) {
                            Row(
                                modifier = Modifier.padding(start = 10.dp, end = 2.dp, top = 6.dp, bottom = 6.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(task.title, style = MaterialTheme.typography.bodyMedium)
                                    val owner = task.ownerId?.let { names[it] ?: it }
                                    Text(
                                        task.status.label + if (owner != null) " · @$owner" else "",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = color,
                                    )
                                }
                                IconButton(onClick = { onRemove(task.id) }, modifier = Modifier.size(44.dp)) {
                                    Icon(
                                        Icons.Filled.Close,
                                        contentDescription = "删除任务",
                                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.size(18.dp),
                                    )
                                }
                            }
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("完成") } },
    )
}
