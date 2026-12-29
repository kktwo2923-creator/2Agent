package com.openminis.app.ui.settings

import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import com.openminis.app.ui.chat.ChatCore
import com.openminis.app.ui.chat.CorePromptOverrides
import com.openminis.app.ui.components.DocumentEditorField
import com.openminis.app.ui.components.MinisTextButton

/**
 * Settings › Agent Runtime › 内置提示词.
 *
 * One editor per kernel (Minis / FreeHand / Pi). Each starts from the project's
 * built-in prompt ([CorePromptOverrides.defaultFor] = kernel profile + shared Android
 * host prompt); saving stores an override for that kernel only, and 恢复默认 drops it
 * again. Mirrors the Soul editor: the built-in prompt stays the fallback, so an
 * untouched install sends byte-for-byte the same system prompt as before.
 */
@Composable
fun CorePromptsScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    val cores = remember { ChatCore.entries.toList() }
    var drafts by remember { mutableStateOf<Map<ChatCore, String>>(emptyMap()) }
    var baselines by remember { mutableStateOf<Map<ChatCore, String>>(emptyMap()) }
    var customized by remember { mutableStateOf<Set<ChatCore>>(emptySet()) }
    var loaded by remember { mutableStateOf(false) }
    var pendingReset by remember { mutableStateOf<ChatCore?>(null) }
    var showDiscard by remember { mutableStateOf(false) }

    fun dirty(core: ChatCore): Boolean =
        loaded && drafts[core].orEmpty().trim() != baselines[core].orEmpty().trim()

    val anyDirty = cores.any { dirty(it) }
    val attemptBack: () -> Unit = { if (anyDirty) showDiscard = true else onBack() }
    BackHandler(enabled = anyDirty) { showDiscard = true }

    LaunchedEffect(Unit) {
        val stored = cores.associateWith { core ->
            CorePromptOverrides.saved(context, core) ?: CorePromptOverrides.defaultFor(core)
        }
        drafts = stored
        baselines = stored
        customized = cores.filter { CorePromptOverrides.isCustomized(context, core) }.toSet()
        loaded = true
    }

    fun save(core: ChatCore) {
        val text = drafts[core].orEmpty()
        if (!CorePromptOverrides.save(context, core, text)) {
            Toast.makeText(
                context,
                "内容超过 ${CorePromptOverrides.MAX_CHARS} 字符上限，未保存",
                Toast.LENGTH_SHORT,
            ).show()
            return
        }
        val kept = text.trim()
        drafts = drafts + (core to kept)
        baselines = baselines + (core to kept)
        customized = if (kept.isEmpty()) customized - core else customized + core
        Toast.makeText(context, "${coreTitle(core)}提示词已保存，下一轮对话生效", Toast.LENGTH_SHORT).show()
    }

    fun reset(core: ChatCore) {
        CorePromptOverrides.reset(context, core)
        val projectDefault = CorePromptOverrides.defaultFor(core)
        drafts = drafts + (core to projectDefault)
        baselines = baselines + (core to projectDefault)
        customized = customized - core
        Toast.makeText(context, "${coreTitle(core)}已恢复项目默认提示词", Toast.LENGTH_SHORT).show()
    }

    SettingsScaffold(title = "内置提示词", onBack = attemptBack) {
        SettingsSection {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 12.dp),
            ) {
                Text(
                    "默认内容就是项目内置提示词（按全部功能开启渲染，未改动时与原版完全一致）。" +
                        "保存后只替换所编辑内核的内置提示词，下一轮对话生效；" +
                        "人格（SOUL.md）、技能、MCP、记忆与运行信息仍由宿主追加，子代理不受影响。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        for (core in cores) {
            val draft = drafts[core].orEmpty()
            val overLimit = draft.length > CorePromptOverrides.MAX_CHARS
            val changed = dirty(core)
            SettingsSection(
                header = coreTitle(core) + if (core in customized) " · 已自定义" else " · 项目默认",
                footer = coreFooter(core),
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 8.dp),
                ) {
                    DocumentEditorField(
                        value = draft,
                        onValueChange = { drafts = drafts + (core to it) },
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(340.dp),
                        textStyle = MaterialTheme.typography.bodySmall.copy(
                            fontFamily = FontFamily.Monospace,
                        ),
                        placeholder = "输入${coreTitle(core)}的自定义提示词…",
                        contentPadding = PaddingValues(12.dp),
                        outlined = true,
                        ownScroll = true,
                    )
                    Spacer(Modifier.height(6.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Text(
                            text = if (overLimit) "已超出 ${CorePromptOverrides.MAX_CHARS} 字符"
                            else "${draft.length} 字符",
                            style = MaterialTheme.typography.bodySmall,
                            color = if (overLimit) Color(0xFFFF3B30)
                            else MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.weight(1f),
                        )
                        MinisTextButton(
                            onClick = { pendingReset = core },
                            enabled = loaded && core in customized,
                        ) { Text("恢复默认") }
                        MinisTextButton(
                            onClick = { save(core) },
                            enabled = loaded && changed && !overLimit,
                        ) { Text("保存") }
                    }
                }
            }
        }
        Spacer(Modifier.height(24.dp))
    }

    pendingReset?.let { core ->
        AlertDialog(
            onDismissRequest = { pendingReset = null },
            title = { Text("恢复默认提示词？") },
            text = { Text("将清除 ${coreTitle(core)}的自定义提示词，恢复为项目默认内置提示词。") },
            confirmButton = {
                MinisTextButton(onClick = {
                    pendingReset = null
                    reset(core)
                }) { Text("恢复默认") }
            },
            dismissButton = {
                MinisTextButton(onClick = { pendingReset = null }) { Text("取消") }
            },
        )
    }

    if (showDiscard) {
        AlertDialog(
            onDismissRequest = { showDiscard = false },
            title = { Text("放弃修改？") },
            text = { Text("你对内置提示词的修改尚未保存。") },
            confirmButton = {
                MinisTextButton(onClick = {
                    showDiscard = false
                    onBack()
                }) { Text("放弃修改") }
            },
            dismissButton = {
                MinisTextButton(onClick = { showDiscard = false }) { Text("继续编辑") }
            },
        )
    }
}

private fun coreTitle(core: ChatCore): String = when (core) {
    ChatCore.MINIS -> "Minis 内核"
    ChatCore.FREEHAND -> "FreeHand 内核"
    ChatCore.PI -> "Pi 内核"
}

private fun coreFooter(core: ChatCore): String = when (core) {
    ChatCore.MINIS -> "默认：项目内置的 Minis 宿主提示词（Minis 内核不另加专属文段）。"
    ChatCore.FREEHAND -> "默认：项目内置的 FreeHand 执行文段 + 共享的 Android 宿主提示词。"
    ChatCore.PI -> "默认：项目内置的 Pi 执行文段 + 共享的 Android 宿主提示词。"
}
