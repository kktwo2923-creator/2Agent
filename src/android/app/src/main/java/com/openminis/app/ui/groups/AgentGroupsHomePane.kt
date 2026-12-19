package com.openminis.app.ui.groups

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Groups
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import kotlinx.coroutines.delay
import com.openminis.app.agent.groups.AgentGroup
import com.openminis.app.agent.groups.GroupMember
import com.openminis.app.agent.groups.GroupMessage
import com.openminis.app.agent.groups.GroupStatus
import com.openminis.app.ui.components.SectionDesign
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * The home-screen "群组" tab: groups are first-class residents next to
 * conversations instead of living only behind Settings.
 *
 * Rows read like a messenger list rather than a settings card: an overlapping
 * avatar cluster on the left, room name plus the newest message on the right,
 * and time / routing / usage as the quiet third tier. The action button opens
 * the full group manager (templates, creation, deletion).
 */
@Composable
fun AgentGroupsHomePane(
    onOpen: (String) -> Unit,
    onManage: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val vm: AgentGroupsViewModel = viewModel()
    val state by vm.state.collectAsState()
    LaunchedEffect(Unit) { vm.refresh() }

    // Coming back from a room must refresh previews, tokens and status: the pane
    // stays composed underneath the pushed route, so a first-composition load
    // alone would show a stale list.
    val lifecycleOwner = androidx.compose.ui.platform.LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        var resumedOnce = false
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                if (resumedOnce) vm.refresh() else resumedOnce = true
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    // One foreground-only clock for the whole pane. It only updates Compose
    // state; unlike vm.refresh(), it never reads the group store from disk.
    var relativeNowMs by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(lifecycleOwner) {
        lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            relativeNowMs = System.currentTimeMillis()
            while (true) {
                val waitMs = 60_000L - (System.currentTimeMillis() % 60_000L) + 50L
                delay(waitMs)
                relativeNowMs = System.currentTimeMillis()
            }
        }
    }

    Column(
        modifier = modifier.fillMaxSize().background(MaterialTheme.colorScheme.background),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(start = 16.dp, end = 8.dp, top = 6.dp, bottom = 2.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                "Agent 群组",
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.weight(1f),
            )
            if (state.groups.isNotEmpty()) {
                Text(
                    "${state.groups.size} 个群",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            TextButton(onClick = onManage) { Text("管理 / 新建") }
        }
        when {
            state.loading && state.groups.isEmpty() -> Box(
                modifier = Modifier.fillMaxSize(),
                contentAlignment = Alignment.Center,
            ) { CircularProgressIndicator() }
            state.groups.isEmpty() -> Column(
                modifier = Modifier.fillMaxSize().padding(28.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center,
            ) {
                Icon(
                    Icons.Outlined.Groups,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(48.dp),
                )
                Spacer(Modifier.size(10.dp))
                Text("还没有群组", style = MaterialTheme.typography.titleMedium)
                Text(
                    "让 2–6 个子代理组成一个群，共享目标、任务看板与对话。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.padding(top = 6.dp),
                )
                TextButton(onClick = onManage, modifier = Modifier.padding(top = 8.dp)) { Text("新建群组") }
            }
            else -> LazyColumn(
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                items(state.groups, key = { it.id }) { group ->
                    HomeGroupRow(
                        group = group,
                        names = state.roster.associate { it.id to it.name },
                        preview = state.previews[group.id],
                        relativeNowMs = relativeNowMs,
                        onClick = { onOpen(group.id) },
                    )
                }
            }
        }
    }
}

/**
 * Overlapping seat avatars, the way a messenger shows a group: the first seats
 * stay fully visible and the rest tuck behind, with a ring in the row colour so
 * the overlap reads as depth instead of a smear.
 */
@Composable
internal fun GroupAvatarCluster(
    members: List<GroupMember>,
    names: Map<String, String>,
    size: Dp,
    max: Int = 4,
    ringColor: Color = MaterialTheme.colorScheme.surface,
) {
    Row(horizontalArrangement = Arrangement.spacedBy(-size * 0.3f)) {
        members.take(max).forEach { member ->
            Box(
                modifier = Modifier.size(size).clip(CircleShape).background(ringColor).padding(1.5.dp),
            ) {
                GroupAvatar(member, names[member.agentId] ?: member.agentId, size - 3.dp)
            }
        }
        if (members.size > max) {
            Box(
                modifier = Modifier
                    .size(size)
                    .clip(CircleShape)
                    .background(ringColor)
                    .padding(1.5.dp),
                contentAlignment = Alignment.Center,
            ) {
                Box(
                    modifier = Modifier
                        .size(size - 3.dp)
                        .clip(CircleShape)
                        .background(MaterialTheme.colorScheme.surfaceContainerHighest),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        "+${members.size - max}",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
}

@Composable
private fun HomeGroupRow(
    group: AgentGroup,
    names: Map<String, String>,
    preview: GroupMessage?,
    relativeNowMs: Long,
    onClick: () -> Unit,
) {
    val statusColor = when (group.status) {
        GroupStatus.ACTIVE -> MaterialTheme.colorScheme.primary
        GroupStatus.PAUSED -> MaterialTheme.colorScheme.tertiary
        GroupStatus.DONE -> MaterialTheme.colorScheme.onSurfaceVariant
    }
    val previewText = remember(preview, names) { previewLine(preview, names) }

    Surface(
        color = SectionDesign.cardColor(),
        shape = SectionDesign.CardShape,
        modifier = Modifier.fillMaxWidth().clickable(onClick = onClick),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            GroupAvatarCluster(group.members, names, 40.dp)
            Spacer(Modifier.width(12.dp))
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        group.name,
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    if (preview != null) {
                        Text(
                            relativeTime(preview.createdAt, relativeNowMs),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                Text(
                    previewText ?: group.goal.ifBlank { "还没有消息，点进去开始第一轮。" },
                    style = MaterialTheme.typography.bodySmall,
                    color = if (previewText == null) MaterialTheme.colorScheme.onSurfaceVariant
                    else MaterialTheme.colorScheme.onSurface,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(modifier = Modifier.size(6.dp).clip(CircleShape).background(statusColor))
                    Spacer(Modifier.width(4.dp))
                    Text(
                        "${if (group.status == GroupStatus.PAUSED) "待你恢复" else group.status.label} · " +
                            "${group.routing.label} · ${group.members.size} 人 · " +
                            formatGroupTokens(group.spentTotalTokens) + " tokens",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}

/** "我：…" for the user, "名字：…" for a member, plain text for a system note. */
private fun previewLine(message: GroupMessage?, names: Map<String, String>): String? {
    if (message == null) return null
    val text = message.text.trim().replace('\n', ' ')
    if (text.isEmpty()) return null
    val speaker = when (message.role) {
        GroupMessage.ROLE_USER -> "我"
        GroupMessage.ROLE_AGENT -> message.speakerName.ifBlank {
            message.speakerId?.let { names[it] ?: it } ?: "成员"
        }
        else -> return text
    }
    return "$speaker：$text"
}

private fun relativeTime(epochMs: Long, now: Long = System.currentTimeMillis()): String {
    if (epochMs <= 0L) return ""
    val diff = now - epochMs
    return when {
        diff < 60_000L -> "刚刚"
        diff < 3_600_000L -> "${diff / 60_000L} 分钟前"
        diff < 86_400_000L -> SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date(epochMs))
        diff < 7 * 86_400_000L -> SimpleDateFormat("MM-dd", Locale.getDefault()).format(Date(epochMs))
        else -> SimpleDateFormat("yyyy-MM-dd", Locale.getDefault()).format(Date(epochMs))
    }
}
