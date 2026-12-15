package com.openminis.app.ui.settings

import com.openminis.app.R
import com.openminis.app.ui.components.MinisTextButton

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
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import android.content.Context
import android.widget.Toast
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.OutlinedTextField
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.input.ImeAction
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.openminis.app.agent.SoulStore
import com.openminis.app.data.MemoryGlobalPrefs
import com.openminis.app.data.repository.MemoryRepository
import com.openminis.app.ui.components.DocumentEditorField
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Shared by both file editors. Never keep a memory document in saved instance state.
 * Null means not loaded; the empty string is a valid, editable document.
 */
internal class MemoryDocument {
    var original by mutableStateOf<String?>(null)
        private set
    var draft by mutableStateOf("")
    var readFailed by mutableStateOf(false)
        private set
    var saveFailed by mutableStateOf(false)
        private set
    var saving by mutableStateOf(false)
        private set

    suspend fun load(repository: MemoryRepository, name: String) {
        readFailed = false
        try {
            val text = withContext(Dispatchers.IO) { repository.readFile(name) }
            original = text
            draft = text
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            readFailed = true
        }
    }

    fun cancelEdit() {
        draft = original.orEmpty()
        saveFailed = false
    }

    /** Commit exactly the submitted revision. Typing during a write must not close the editor. */
    suspend fun save(context: Context, repository: MemoryRepository, name: String): Boolean {
        val expected = original ?: return false
        if (saving) return false
        saving = true
        saveFailed = false
        val submitted = draft
        try {
            val saved = withContext(Dispatchers.IO) {
                if (!repository.saveIfUnchanged(name, expected, submitted)) return@withContext null
                if (name == "SOUL.md") {
                    // The repository restores hidden profile fields. Re-read only the editor view.
                    SoulStore.refreshCache(context)
                    repository.readFile(name)
                } else submitted
            }
            if (saved == null) {
                saveFailed = true
                return false
            }
            original = saved
            if (draft != submitted) return false
            draft = saved
            return true
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            saveFailed = true
            return false
        } finally {
            saving = false
        }
    }
}

@Composable
internal fun rememberMemoryDocument(repository: MemoryRepository, name: String): MemoryDocument {
    val document = remember(repository, name) { MemoryDocument() }
    LaunchedEffect(document) { document.load(repository, name) }
    return document
}

@Composable
internal fun MemoryLoadStatus(failed: Boolean, retry: () -> Unit) {
    if (failed) {
        Column(Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) {
            Text(stringResource(R.string.memory_load_failed), color = MaterialTheme.colorScheme.error)
            MinisTextButton(onClick = retry) { Text(stringResource(R.string.usage_retry)) }
        }
    } else {
        LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
    }
}

@Composable
internal fun MemorySaveStatus(document: MemoryDocument) {
    if (document.saving) LinearProgressIndicator(Modifier.fillMaxWidth())
    if (document.saveFailed) {
        Text(
            stringResource(R.string.memory_save_conflict),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.error,
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
        )
    }
}

/** A local, case-insensitive filter. A query never triggers a new file read. */
internal fun filterMemoryFiles(
    files: List<MemoryRepository.MemoryFileInfo>,
    query: String,
): List<MemoryRepository.MemoryFileInfo> {
    val term = query.trim()
    if (term.isEmpty()) return files
    return files.filter { it.name.contains(term, ignoreCase = true) || it.preview.contains(term, ignoreCase = true) }
}

@Composable
fun MemoryManagementScreen(
    memoryRepository: MemoryRepository,
    onBack: () -> Unit,
    onFileClick: (fileName: String, isGlobal: Boolean) -> Unit = { _, _ -> },
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var files by remember(memoryRepository) { mutableStateOf<List<MemoryRepository.MemoryFileInfo>?>(null) }
    var failed by remember { mutableStateOf(false) }
    var refresh by remember { mutableStateOf(0) }
    var query by rememberSaveable { mutableStateOf("") }
    var deleteFileName by remember { mutableStateOf<String?>(null) }
    var deleting by remember { mutableStateOf(false) }
    val deleteFailed = stringResource(R.string.memory_delete_failed)
    var globalMemoryOn by remember { mutableStateOf(MemoryGlobalPrefs.isGlobalEnabled(context)) }

    // Re-query on return from a file editor, including on hosts that keep this screen composed.
    LaunchedEffect(memoryRepository, lifecycle, refresh) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            failed = false
            try {
                files = withContext(Dispatchers.IO) { memoryRepository.listAllFiles() }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                failed = true
            }
        }
    }

    val all = files
    val visible = remember(all, query) { filterMemoryFiles(all.orEmpty(), query) }
    SettingsScaffold(title = stringResource(R.string.memory_title), onBack = onBack, scrollable = false) {
        LazyColumn(modifier = Modifier.fillMaxSize()) {
            item(key = "default") {
                SettingsSection(
                    header = stringResource(R.string.settings_memory_global_header),
                    footer = stringResource(R.string.memory_default_help),
                ) {
                    SettingsSwitchRow(
                        title = stringResource(R.string.settings_memory_global_enabled_title),
                        subtitle = stringResource(R.string.settings_memory_global_enabled_subtitle),
                        checked = globalMemoryOn,
                        onCheckedChange = {
                            globalMemoryOn = it
                            MemoryGlobalPrefs.setGlobalEnabled(context, it)
                        },
                        showDivider = false,
                    )
                }
            }
            if (failed || all == null) {
                item { Box(Modifier.padding(16.dp)) { MemoryLoadStatus(failed) { refresh++ } } }
            } else if (all.isEmpty()) {
                item {
                    Column(
                        modifier = Modifier.fillMaxWidth().padding(32.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.Center,
                    ) {
                        Text(stringResource(R.string.memory_empty_title), style = MaterialTheme.typography.titleMedium)
                        Spacer(modifier = Modifier.height(8.dp))
                        Text(
                            stringResource(R.string.memory_empty_description),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            } else {
                item(key = "filter") {
                    val focus = LocalFocusManager.current
                    OutlinedTextField(
                        value = query,
                        onValueChange = { query = it },
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
                        singleLine = true,
                        label = { Text(stringResource(R.string.memory_filter_label)) },
                        leadingIcon = { Icon(Icons.Default.Search, contentDescription = null) },
                        trailingIcon = if (query.isEmpty()) null else {
                            {
                                IconButton(onClick = { query = "" }) {
                                    Icon(Icons.Default.Close, contentDescription = stringResource(R.string.chat_search_clear))
                                }
                            }
                        },
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                        keyboardActions = KeyboardActions(onSearch = { focus.clearFocus() }),
                    )
                }
                if (visible.isEmpty()) {
                    item {
                        Text(
                            stringResource(R.string.memory_filter_no_match),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(horizontal = 32.dp, vertical = 12.dp),
                        )
                    }
                } else {
                    item {
                        SettingsSection(header = stringResource(R.string.memory_section_files), topGap = 4.dp) {}
                    }
                    itemsIndexed(visible, key = { _, file -> file.name }) { index, file ->
                        val top = if (index == 0) 14.dp else 0.dp
                        val bottom = if (index == visible.lastIndex) 14.dp else 0.dp
                        Column(
                            modifier = Modifier
                                .padding(horizontal = 16.dp)
                                .clip(RoundedCornerShape(top, top, bottom, bottom))
                                .background(MaterialTheme.colorScheme.surfaceContainerLow),
                        ) {
                            MemoryFileRow(
                                file = file,
                                onClick = { if (!deleting) onFileClick(file.name, file.isGlobal) },
                                onDelete = if (file.isGlobal) null else { { if (!deleting) deleteFileName = file.name } },
                            )
                            if (index < visible.lastIndex) HorizontalDivider(
                                modifier = Modifier.padding(start = 16.dp),
                                color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f),
                            )
                        }
                    }
                    item {
                        Text(
                            stringResource(R.string.memory_files_help),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(horizontal = 32.dp, vertical = 8.dp),
                        )
                    }
                }
            }
            item { Spacer(Modifier.height(16.dp)) }
        }
    }

    deleteFileName?.let { name ->
        AlertDialog(
            onDismissRequest = { if (!deleting) deleteFileName = null },
            title = { Text(stringResource(R.string.memory_delete_confirm_title, name)) },
            text = { Text(stringResource(R.string.memory_delete_confirm_text)) },
            confirmButton = {
                MinisTextButton(enabled = !deleting, onClick = {
                    deleting = true
                    scope.launch {
                        val removed = try {
                            withContext(Dispatchers.IO) { memoryRepository.deleteFile(name) }
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (_: Exception) {
                            false
                        }
                        if (!removed) Toast.makeText(context, deleteFailed, Toast.LENGTH_SHORT).show()
                        else files = files?.filterNot { it.name == name }
                        refresh++
                        deleting = false
                        deleteFileName = null
                    }
                }) {
                    Text(stringResource(R.string.common_delete), color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = {
                MinisTextButton(enabled = !deleting, onClick = { deleteFileName = null }) {
                    Text(stringResource(R.string.common_cancel))
                }
            },
        )
    }
}

@Composable
private fun MemoryFileRow(
    file: MemoryRepository.MemoryFileInfo,
    onClick: () -> Unit,
    onDelete: (() -> Unit)?,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                // [T-android-memory-row-date-wrap] The name+size group flexes and
                // truncates; the date never wraps.
                //
                // Previously neither child had a weight, so the name group claimed
                // its full intrinsic width and the date was left with the
                // remainder. A daily-log name is itself a date ("2026-08-16.md"),
                // which is long enough that the 16-char "yyyy-MM-dd HH:mm" stamp no
                // longer fit — it wrapped to two lines and made that one row
                // visibly taller than its neighbours (user-reported).
                //
                // Giving the name group weight(1f, fill = false) lets it shrink
                // only as far as needed, and maxLines/ellipsis on the NAME means
                // the truncation lands on the element that can afford it. softWrap
                // = false on the date is the actual guarantee of a uniform row
                // height — the date is short, fixed-width, and the one thing that
                // must never reflow. Deliberately NOT solved by shortening the
                // format: the time is real information, and dropping it would only
                // move the threshold rather than remove it.
                Row(
                    modifier = Modifier.weight(1f, fill = false),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text(
                        file.name,
                        style = MaterialTheme.typography.bodyLarge,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false),
                    )
                    if (file.fileSize.isNotBlank()) {
                        Text(
                            file.fileSize,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f),
                            maxLines = 1,
                            softWrap = false,
                        )
                    }
                }
                Spacer(modifier = Modifier.width(8.dp))
                Text(
                    file.modifiedDate,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    softWrap = false,
                )
            }
            if (file.preview.isNotBlank()) {
                Text(
                    file.preview,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.padding(top = 2.dp),
                )
            }
        }
        // [T-memory-file-delete-entrypoint] Daily logs are deletable per the
        // repository contract, but the row previously accepted onDelete and
        // never rendered it — the confirm dialog was unreachable, so users
        // could not delete memory files at all (iOS exposes this via
        // List .onDelete swipe). An always-visible trash button is the
        // Android-convention equivalent; GLOBAL.md passes onDelete = null
        // and keeps its chevron-only layout.
        if (onDelete != null) {
            IconButton(onClick = onDelete, modifier = Modifier.size(32.dp)) {
                Icon(
                    Icons.Outlined.Delete,
                    contentDescription = stringResource(R.string.common_delete),
                    tint = MaterialTheme.colorScheme.error.copy(alpha = 0.8f),
                    modifier = Modifier.size(20.dp),
                )
            }
        }
        Icon(
            Icons.AutoMirrored.Filled.KeyboardArrowRight,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f),
            modifier = Modifier.size(20.dp),
        )
    }
}

/** The Save button is always visible, but cannot write an uninitialized buffer. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MemoryFileEditScreen(
    fileName: String,
    isGlobal: Boolean,
    memoryRepository: MemoryRepository,
    onBack: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val document = rememberMemoryDocument(memoryRepository, fileName)
    val savedToastText = stringResource(R.string.memory_save_toast)
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(fileName) },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = stringResource(R.string.common_back))
                    }
                },
                actions = {
                    MinisTextButton(
                        enabled = document.original != null && !document.saving,
                        onClick = {
                            scope.launch {
                                if (document.save(context, memoryRepository, fileName)) {
                                    Toast.makeText(context, savedToastText, Toast.LENGTH_SHORT).show()
                                }
                            }
                        },
                    ) { Text(stringResource(R.string.memory_action_save)) }
                },
            )
        },
    ) { padding ->
        Column(
            modifier = Modifier.fillMaxSize().padding(padding).padding(horizontal = 16.dp),
        ) {
            Spacer(Modifier.height(8.dp))
            if (document.original == null) {
                MemoryLoadStatus(document.readFailed) {
                    scope.launch { document.load(memoryRepository, fileName) }
                }
            } else {
                MemorySaveStatus(document)
                DocumentEditorField(
                    value = document.draft,
                    onValueChange = { document.draft = it },
                    textStyle = MaterialTheme.typography.bodySmall.copy(
                        fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace,
                    ),
                    placeholder = stringResource(R.string.memory_editor_placeholder),
                    outlined = true,
                    modifier = Modifier.weight(1f).fillMaxWidth(),
                )
                if (isGlobal) {
                    Text(
                        stringResource(R.string.memory_global_help),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                    )
                }
            }
            Spacer(Modifier.height(16.dp))
        }
    }
}
