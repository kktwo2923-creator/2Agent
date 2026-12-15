package com.openminis.app.ui.chat

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.Undo
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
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
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.openminis.app.R
import com.openminis.app.data.repository.MemoryRepository
import com.openminis.app.ui.settings.SettingsSection
import androidx.compose.runtime.key
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.platform.LocalContext
import com.openminis.app.ui.components.MinisTextButton
import com.openminis.app.ui.settings.MemoryLoadStatus
import com.openminis.app.ui.settings.MemorySaveStatus
import com.openminis.app.ui.settings.SettingsRow
import com.openminis.app.ui.settings.rememberMemoryDocument
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** A projection of the next prompt, not a record of what any previous turn received. */
@Composable
fun SessionMemorySheet(
    memoryRepository: MemoryRepository,
    memoryEnabled: Boolean,
    toolRecords: List<MemoryToolRecord>,
    onDismiss: () -> Unit,
    onRevokeRecord: (MemoryToolRecord) -> MemoryRepository.EntryMutationResult,
    onSaveRecord: (MemoryToolRecord, String) -> MemoryRepository.EntryMutationResult,
) {
    // Remove stale rows, details and pending loads immediately on a session toggle.
    key(memoryRepository, memoryEnabled) {
        MemorySheetContent(
            memoryRepository, memoryEnabled, if (memoryEnabled) toolRecords else emptyList(),
            onDismiss, onRevokeRecord, onSaveRecord,
        )
    }
}

@Composable
private fun MemorySheetContent(
    memoryRepository: MemoryRepository,
    memoryEnabled: Boolean,
    toolRecords: List<MemoryToolRecord>,
    onDismiss: () -> Unit,
    onRevokeRecord: (MemoryToolRecord) -> MemoryRepository.EntryMutationResult,
    onSaveRecord: (MemoryToolRecord, String) -> MemoryRepository.EntryMutationResult,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var mode by remember { mutableStateOf<MemorySheetMode>(MemorySheetMode.List) }
    var isEditing by remember(mode) { mutableStateOf(false) }
    var editedContent by remember(mode) { mutableStateOf("") }
    var savedToastVisible by remember { mutableStateOf(false) }
    var showRevokeConfirm by remember { mutableStateOf(false) }
    var mutationResult by remember { mutableStateOf<MemoryRepository.EntryMutationResult?>(null) }
    var mutating by remember { mutableStateOf(false) }

    LaunchedEffect(savedToastVisible) {
        if (savedToastVisible) {
            delay(1500)
            savedToastVisible = false
        }
    }

    val title = when (val m = mode) {
        MemorySheetMode.List -> stringResource(R.string.session_memory_title)
        is MemorySheetMode.AutoFile -> m.fileName
        is MemorySheetMode.Write -> m.record.title
        is MemorySheetMode.Get -> m.record.title
    }
    // Load only a selected file, never the truncated bytes in the prompt projection.
    val selected = mode as? MemorySheetMode.AutoFile
    val document = if (selected != null) rememberMemoryDocument(memoryRepository, selected.fileName) else null
    val busy = mutating || document?.saving == true
    fun goBack(): Boolean {
        if (busy) return true
        if (mode == MemorySheetMode.List) return false
        savedToastVisible = false
        if (isEditing) {
            document?.cancelEdit()
            isEditing = false
        } else {
            mode = MemorySheetMode.List
        }
        return true
    }

    StandardChatSheet(
        title = title,
        onDismiss = onDismiss,
        grouped = true,
        onBack = { goBack() },
        leadingAction = if (mode != MemorySheetMode.List) {
            {
                IconButton(onClick = { goBack() }, enabled = !busy) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                        contentDescription = stringResource(R.string.memory_action_back),
                    )
                }
            }
        } else null,
    ) {
        when (val m = mode) {
            MemorySheetMode.List -> ListBody(
                memoryRepository = memoryRepository,
                memoryEnabled = memoryEnabled,
                toolRecords = toolRecords,
                onAutoItemClick = { mode = MemorySheetMode.AutoFile(it.fileName) },
                onWriteClick = { mode = MemorySheetMode.Write(it) },
                onGetClick = { mode = MemorySheetMode.Get(it) },
            )

            is MemorySheetMode.AutoFile -> {
                if (document == null) return@StandardChatSheet
                val original = document.original
                if (original == null) {
                    MemoryLoadStatus(document.readFailed) {
                        scope.launch { document.load(memoryRepository, m.fileName) }
                    }
                } else Column(modifier = Modifier.fillMaxSize()) {
                    DetailToolbar(
                        showEdit = !isEditing,
                        showSave = isEditing,
                        showRevoke = false,
                        enabled = !busy,
                        onEdit = { savedToastVisible = false; isEditing = true },
                        onSave = {
                            scope.launch {
                                if (document.save(context, memoryRepository, m.fileName)) {
                                    isEditing = false
                                    savedToastVisible = true
                                }
                            }
                        },
                        onRevoke = {},
                    )
                    MemorySaveStatus(document)
                    MemoryFileViewerBody(
                        initialContent = if (original.isEmpty()) stringResource(R.string.memory_file_empty) else original,
                        isEditing = isEditing,
                        editedContent = document.draft,
                        onEditedContentChange = { document.draft = it },
                        showSavedToast = savedToastVisible,
                    )
                }
            }

            is MemorySheetMode.Write -> Column(modifier = Modifier.fillMaxSize()) {
                val canEditOrRevoke = m.record.writtenContent != null
                DetailToolbar(
                    showEdit = canEditOrRevoke && !isEditing,
                    showSave = canEditOrRevoke && isEditing,
                    showRevoke = canEditOrRevoke && !isEditing,
                    enabled = !busy,
                    onEdit = {
                        savedToastVisible = false
                        isEditing = true
                        editedContent = m.record.writtenContent.orEmpty()
                    },
                    onSave = {
                        if (!mutating) {
                            mutating = true
                            val submitted = editedContent
                            scope.launch {
                                try {
                                    val result = withContext(Dispatchers.IO) { onSaveRecord(m.record, submitted) }
                                    if (result is MemoryRepository.EntryMutationResult.Success) {
                                        mode = MemorySheetMode.Write(m.record.copy(writtenContent = submitted))
                                        isEditing = false
                                        savedToastVisible = true
                                    } else mutationResult = result
                                } finally {
                                    mutating = false
                                }
                            }
                        }
                    },
                    onRevoke = { showRevokeConfirm = true },
                )
                MemoryWriteDetailBody(
                    record = m.record,
                    isEditing = isEditing,
                    editedContent = editedContent,
                    onEditedContentChange = { if (!mutating) editedContent = it },
                    showSavedToast = savedToastVisible,
                )
            }

            is MemorySheetMode.Get -> MemoryGetDetailBody(record = m.record)
        }
    }

    val writeMode = mode as? MemorySheetMode.Write
    if (showRevokeConfirm && writeMode != null) {
        RevokeConfirmDialog(
            onConfirm = {
                showRevokeConfirm = false
                mutating = true
                scope.launch {
                    try {
                        val result = withContext(Dispatchers.IO) { onRevokeRecord(writeMode.record) }
                        mutationResult = result
                        if (result is MemoryRepository.EntryMutationResult.Success) mode = MemorySheetMode.List
                    } finally {
                        mutating = false
                    }
                }
            },
            onDismiss = { showRevokeConfirm = false },
        )
    }
    mutationResult?.let { result ->
        MutationResultDialog(result = result, onDismiss = { mutationResult = null })
    }
}

/** Metadata only. The repository owns date selection, ordering and prompt limits. */
internal data class AutoItem(
    val fileName: String,
    val source: MemoryRepository.PromptSource? = null,
)

internal fun memorySourceRows(
    memoryEnabled: Boolean,
    promptSources: () -> List<MemoryRepository.PromptSource>,
): List<AutoItem> = buildList {
    // SOUL is independent of memory; its editor uses readFile, never raw profile fields.
    add(AutoItem("SOUL.md"))
    if (!memoryEnabled) return@buildList
    val sources = promptSources()
    // Even a missing GLOBAL can be opened to create it; it is not an injection.
    add(AutoItem("GLOBAL.md", sources.firstOrNull { it.fileName == "GLOBAL.md" }))
    for (source in sources) {
        if (source.fileName != "GLOBAL.md" && source.fileName != "SOUL.md") {
            add(AutoItem(source.fileName, source))
        }
    }
}

@Composable
private fun ListBody(
    memoryRepository: MemoryRepository,
    memoryEnabled: Boolean,
    toolRecords: List<MemoryToolRecord>,
    onAutoItemClick: (AutoItem) -> Unit,
    onWriteClick: (MemoryToolRecord) -> Unit,
    onGetClick: (MemoryToolRecord) -> Unit,
) {
    // This effect re-enters on every return from a detail, including edits and revocations.
    var rows by remember { mutableStateOf<List<AutoItem>?>(null) }
    var failed by remember { mutableStateOf(false) }
    var retry by remember { mutableStateOf(0) }
    LaunchedEffect(memoryRepository, memoryEnabled, toolRecords, retry) {
        failed = false
        try {
            rows = withContext(Dispatchers.IO) {
                memorySourceRows(memoryEnabled) { memoryRepository.promptSources() }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            failed = true
        }
    }
    LazyColumn(modifier = Modifier.fillMaxSize()) {
        item {
            SettingsSection(
                header = stringResource(R.string.memory_sources_title),
                footer = stringResource(if (memoryEnabled) R.string.memory_sources_help else R.string.memory_sources_off),
            ) {
                val items = rows
                if (failed || items == null) {
                    MemoryLoadStatus(failed) { retry++ }
                } else items.forEachIndexed { index, item ->
                    val source = item.source
                    val detail = when {
                        item.fileName == "SOUL.md" -> stringResource(R.string.memory_soul_separate)
                        source == null -> stringResource(R.string.memory_global_empty)
                        source.shortened -> stringResource(
                            R.string.memory_source_partial, source.shownBytes, source.sourceBytes,
                        )
                        else -> stringResource(R.string.memory_source_full, source.shownBytes)
                    }
                    SettingsRow(
                        title = item.fileName,
                        subtitle = detail,
                        onClick = { onAutoItemClick(item) },
                        showDivider = index < items.lastIndex,
                    )
                }
            }
        }

        // ── Section 2: Tool Activity (only if non-empty) ──
        if (toolRecords.isNotEmpty()) {
            item {
                SettingsSection(
                    header = stringResource(R.string.memory_section_tool_activity),
                    footer = stringResource(R.string.memory_section_tool_activity_footer),
                ) {
                    toolRecords.forEachIndexed { index, record ->
                        MemoryToolRow(
                            record = record,
                            onClick = {
                                if (record.isWrite) onWriteClick(record) else onGetClick(record)
                            },
                            showDivider = index < toolRecords.size - 1,
                        )
                    }
                }
            }
        }

        item { Spacer(modifier = Modifier.height(24.dp)) }
    }
}

/**
 * Compact toolbar rendered inside the body (above the main content) for
 * detail screens. Sits inside the body slot so it doesn't compete with the
 * sheet's standard header — keeps the header visually identical across all
 * modes (back-arrow / title / close X).
 */
@Composable
private fun DetailToolbar(
    showEdit: Boolean,
    showSave: Boolean,
    showRevoke: Boolean,
    enabled: Boolean,
    onEdit: () -> Unit,
    onSave: () -> Unit,
    onRevoke: () -> Unit,
) {
    if (!showEdit && !showSave && !showRevoke) return
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 8.dp, vertical = 4.dp),
        horizontalArrangement = Arrangement.End,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (showEdit) {
            IconButton(onClick = onEdit, enabled = enabled) {
                Icon(
                    Icons.Default.Edit,
                    contentDescription = stringResource(R.string.memory_action_edit),
                )
            }
        }
        if (showSave) {
            MinisTextButton(onClick = onSave, enabled = enabled) {
                Text(stringResource(R.string.memory_action_save))
            }
        }
        if (showRevoke) {
            IconButton(onClick = onRevoke, enabled = enabled) {
                Icon(
                    Icons.AutoMirrored.Filled.Undo,
                    contentDescription = stringResource(R.string.memory_action_revoke),
                    tint = MaterialTheme.colorScheme.error,
                )
            }
        }
    }
}

/**
 * Row for a single memory tool call. Distinct from [SettingsRow] because
 * the body needs three lines: title, op-type pill, and a monospace preview of
 * the keywords / content the tool wrote or read.
 */
@Composable
private fun MemoryToolRow(
    record: MemoryToolRecord,
    onClick: () -> Unit,
    showDivider: Boolean,
) {
    val opLabel = if (record.isWrite) "memory_write" else "memory_get"
    val opColor = MaterialTheme.colorScheme.primary

    Column(modifier = Modifier.clickable(onClick = onClick)) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 12.dp),
            verticalAlignment = Alignment.Top,
        ) {
            Column(modifier = Modifier.fillMaxWidth()) {
                Text(
                    record.title,
                    style = MaterialTheme.typography.bodyLarge,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Spacer(modifier = Modifier.height(4.dp))
                Box(
                    modifier = Modifier
                        .background(
                            color = opColor.copy(alpha = 0.15f),
                            shape = RoundedCornerShape(4.dp),
                        )
                        .padding(horizontal = 6.dp, vertical = 2.dp),
                ) {
                    Text(
                        opLabel,
                        fontSize = 10.sp,
                        fontWeight = FontWeight.Medium,
                        fontFamily = FontFamily.Monospace,
                        color = opColor,
                    )
                }
                if (record.preview.isNotEmpty()) {
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        record.preview,
                        style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }

        if (showDivider) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 14.dp, end = 14.dp)
                    .height(0.5.dp)
                    .background(MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)),
            )
        }
    }
}

/**
 * Record of a memory tool call in the current session.
 */
data class MemoryToolRecord(
    val title: String,
    val isWrite: Boolean,
    val preview: String,
    val output: String,
    val writtenContent: String? = null,
    val keywords: String? = null,
)

/**
 * Sheet navigation state. Held by [SessionMemorySheet] so a back arrow in the
 * standard sheet header can pop without unmounting the bottom sheet host.
 */
private sealed class MemorySheetMode {
    data object List : MemorySheetMode()
    data class AutoFile(val fileName: String) : MemorySheetMode()
    data class Write(val record: MemoryToolRecord) : MemorySheetMode()
    data class Get(val record: MemoryToolRecord) : MemorySheetMode()
}
