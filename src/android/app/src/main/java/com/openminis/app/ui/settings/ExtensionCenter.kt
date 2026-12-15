package com.openminis.app.ui.settings

import android.content.Context
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.openminis.app.data.repository.MCPRepository
import com.openminis.app.data.repository.SkillRepository
import com.openminis.app.extensions.*
import com.openminis.app.network.NetworkHttp
import kotlinx.coroutines.*
import okhttp3.OkHttpClient

private val skillSources = linkedMapOf("OpenMinis/MinisSkills" to "OpenMinis", "anthropics/skills" to "Anthropic", "openai/skills" to "OpenAI")
private val pluginSources = linkedMapOf(PluginMarket.REGISTRY to "MCP 精选", PluginMarket.OFFICIAL to "Claude 插件市场")
private class Catalog(
    val skills: List<SkillListing> = emptyList(),
    val plugins: List<PluginListing> = emptyList(),
    val error: String? = null,
)
private class Preview(
    val skill: SkillListing? = null, val current: SkillRepository.Skill? = null,
    val plugin: PluginListing? = null, val installed: InstalledPlugin? = null,
    val remove: Boolean = false,
)

/** No request is made from Application.onCreate or while chatting. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ExtensionCenter(
    skills: SkillRepository, mcps: MCPRepository, onBack: () -> Unit, onSkill: (String) -> Unit, onMcp: () -> Unit,
) {
    val prefs = LocalContext.current.getSharedPreferences("extension_repos_v1", Context.MODE_PRIVATE)
    var tab by rememberSaveable { mutableIntStateOf(0) }
    var search by rememberSaveable { mutableStateOf("") }
    var skillsRepo by rememberSaveable { mutableStateOf(skillSources.keys.first()) }
    var pluginsRepo by rememberSaveable { mutableStateOf(pluginSources.keys.first()) }
    var revision by remember { mutableIntStateOf(0) }
    var showSources by remember { mutableStateOf(false) }
    var preview by remember { mutableStateOf<Preview?>(null) }
    var busy by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf("") }
    val scope = rememberCoroutineScope()
    val sources = if (tab == 0) skillSources else pluginSources
    val repo = when (tab) { 0 -> skillsRepo; 1 -> pluginsRepo; else -> "" }
    val client = remember { OkHttpClient() }
    val localSkills by skills.skills.collectAsState()
    val servers by mcps.servers.collectAsState()
    val installed = remember(servers) { PluginManager.installed(servers) }
    val byId = remember(localSkills) { localSkills.associateBy { it.id } }
    val catalogState = remember(repo, tab, revision) { mutableStateOf<Catalog?>(null) }
    val catalog = catalogState.value
    val mode = tab
    LaunchedEffect(catalogState) {
        if (mode == 2) return@LaunchedEffect
        catalogState.value = try {
            withContext(Dispatchers.IO) {
                val http = NetworkHttp.client(NetworkHttp.DEFAULT_TAG, client)
                if (mode == 0) Catalog(skills = SkillMarket(http).browse(repo))
                else Catalog(plugins = PluginMarket(http).browse(repo))
            }
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) { Catalog(error = e.message?.take(180) ?: "仓库加载失败，请重试") }
    }
    fun selectRepo(value: String) {
        if (tab == 0) skillsRepo = value else pluginsRepo = value
        search = ""; message = ""; showSources = false
    }
    fun change(success: String, action: () -> Unit) {
        if (busy) return
        busy = true; message = ""
        scope.launch {
            try {
                withContext(Dispatchers.IO) { action() }
                message = success
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                message = if (e is IllegalArgumentException || e is IllegalStateException) e.message?.take(170) ?: "操作失败"
                    else "写入失败，请检查存储空间及本地配置。未主动覆盖冲突项。"
            } finally { busy = false }
        }
    }
    fun matches(vararg fields: String) = fields.any { it.contains(search.trim(), ignoreCase = true) }
    SettingsScaffold(title = "扩展中心", onBack = onBack, scrollable = false, actions = {
        if (tab != 2) {
            IconButton(enabled = !busy, onClick = { showSources = true }) { Icon(Icons.Outlined.Add, "添加或管理仓库") }
            IconButton(enabled = !busy && catalog != null, onClick = { message = ""; revision++ }) { Icon(Icons.Outlined.Refresh, "刷新在线目录") }
        } else TextButton(onClick = onMcp, enabled = !busy) { Text("管理 MCP") }
    }) {
        TabRow(selectedTabIndex = tab) {
            listOf("技能", "插件", "已安装").forEachIndexed { index, label ->
                Tab(selected = index == tab, enabled = !busy, onClick = { tab = index; search = ""; message = "" }, text = { Text(label) })
            }
        }
        OutlinedTextField(search, { search = it }, modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
            singleLine = true, shape = RoundedCornerShape(18.dp), placeholder = { Text("搜索名称、说明或路径") },
            leadingIcon = { Icon(Icons.Outlined.Search, null) }, trailingIcon = {
                if (search.isNotEmpty()) IconButton(onClick = { search = "" }) { Icon(Icons.Outlined.Clear, "清空搜索") }
            })
        if (tab != 2) {
            Row(Modifier.horizontalScroll(rememberScrollState()).padding(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                for ((name, title) in sources) FilterChip(repo == name, { selectRepo(name) }, { Text(title) }, enabled = !busy)
                FilterChip(repo !in sources, { showSources = true }, { Text(if (repo in sources) "更多仓库" else repo) }, enabled = !busy)
            }
        }
        if (busy || (tab != 2 && catalog == null)) LinearProgressIndicator(Modifier.fillMaxWidth())
        if (message.isNotBlank()) Surface(color = MaterialTheme.colorScheme.secondaryContainer) {
            Row(Modifier.fillMaxWidth().padding(start = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(message, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
                IconButton(onClick = { message = "" }) { Icon(Icons.Outlined.Close, "关闭提示") }
            }
        }
        key(repo, tab, search, revision) {
            LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                if (tab == 2) {
                    val plugins = installed.filter { matches(it.item.id, it.item.repo, it.item.path) }
                    val local = localSkills.filter { matches(it.name, it.id, it.description) }.sortedByDescending { it.installedAt }
                    item { Caption("插件 · ${plugins.size}") }
                    if (plugins.isEmpty()) item { Caption("还没有匹配的商店插件。手动添加的服务仍在「管理 MCP」里。") }
                    items(plugins) { entry ->
                        val item = entry.item
                        ExtensionRow(item.id, "${item.repo} · ${item.version}\n${entry.members.size} 个服务 · ${if (entry.active) "已启用" else "未全部启用"}", true, "管理", !busy) {
                            preview = Preview(installed = entry, plugin = item)
                        }
                    }
                    item { Caption("技能 · ${local.size}  /  点开可编辑、启停或删除") }
                    items(local, key = { "skill:" + it.id }) { s ->
                        ExtensionRow(s.name, s.description.ifBlank { s.id }, false, if (s.isEnabled) "已启用" else "已停用", !busy) { onSkill(s.id) }
                    }
                } else if (catalog == null) {
                    item { Caption("正在读取 ${sources[repo] ?: repo} …") }
                } else if (catalog.error != null) {
                    item { Text(catalog.error, color = MaterialTheme.colorScheme.error) }
                    item { OutlinedButton(onClick = { revision++ }) { Text("重试") } }
                } else if (tab == 0) {
                    val results = catalog.skills.filter { matches(it.name, it.description, it.path) }
                    item { Caption("$repo  ·  ${results.size} 个技能") }
                    if (results.isEmpty()) item { Caption("未找到匹配技能。试试其他关键词或仓库。") }
                    items(results, key = { "s:" + it.path }) { s ->
                        val old = byId[ExtensionFiles.slug(s.name)]
                        ExtensionRow(s.name, s.description.ifBlank { s.path }, false, when {
                            old == null -> "安装"
                            ExtensionFiles.owns(s, old.sourceURL) -> "比对"
                            else -> "本地同名"
                        }, !busy) { preview = Preview(skill = s, current = old) }
                    }
                } else {
                    val results = catalog.plugins.filter { matches(it.id, it.description, it.path, it.servers.values.joinToString()) }
                    item { Caption("${results.size} 个兼容插件 · 仅安装 HTTPS MCP 组件，不运行第三方安装脚本。") }
                    if (results.isEmpty()) item { Caption("没有匹配项，请切换仓库或清空搜索。") }
                    items(results, key = { "p:" + it.path }) { p ->
                        val old = installed.find { it.matches(p) }
                        val label = when {
                            old == null -> "安装"
                            old.item.version != p.version || old.item.servers != p.servers || old.members.size != p.servers.size -> "更新"
                            else -> "已安装"
                        }
                        ExtensionRow(p.id, p.description, true, label, !busy) { preview = Preview(plugin = p, installed = old) }
                    }
                }
            }
        }
    }
    if (showSources) RepoDialog(tab, sources, repo, ::selectRepo, { showSources = false })
    preview?.let { p ->
        val old = p.installed
        val candidate = p.plugin
        val skill = p.skill
        val current = p.current
        val changed = candidate != null && old != null && tab == 1 &&
            (old.item.servers != candidate.servers || old.item.version != candidate.version || old.members.size != candidate.servers.size)
        var check by remember(p) { mutableStateOf<String?>(null) }
        LaunchedEffect(p) {
            if (skill != null && current != null && ExtensionFiles.owns(skill, current.sourceURL)) {
                check = withContext(Dispatchers.Default) { ExtensionFiles.receipt(skill) }
            }
        }
        AlertDialog(onDismissRequest = { preview = null }, title = { Text(if (p.remove) "卸载 ${candidate?.id}？" else skill?.name ?: candidate!!.id, maxLines = 2, overflow = TextOverflow.Ellipsis) },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    if (skill != null) {
                        SkillPreview(skill)
                        if (current != null) Text(when {
                            !ExtensionFiles.owns(skill, current.sourceURL) -> "存在同名本地技能，不会覆盖。"
                            check == null -> "正在比对文件…"
                            check == current.sourceURL -> "与上次安装的快照一致。"
                            else -> "仓库有变化。更新会替换整套文件；本地修改会阻止更新。"
                        }, color = MaterialTheme.colorScheme.primary)
                    } else if (candidate != null) {
                        if (p.remove) Text("移除此插件注册的 ${old!!.members.size} 个服务，不删除手动配置的 MCP。")
                        else PluginPreview(candidate, old, changed, servers)
                    }
                }
            },
            confirmButton = {
                when {
                    skill != null -> when {
                        current == null || (check != null && check != current.sourceURL) -> TextButton(onClick = {
                            preview = null
                            change("${skill.name} 已${if (current == null) "安装" else "更新"}，可在聊天中用 / 选择。") { skills.installMarketSkill(skill, current) }
                        }) { Text(if (current == null) "确认安装" else "更新技能") }
                        else -> TextButton(onClick = { preview = null; onSkill(current.id) }) { Text("查看本地") }
                    }
                    p.remove -> TextButton(onClick = {
                        preview = null; change("已卸载插件") { mcps.changePlugin(old, null) }
                    }) { Text("确认卸载", color = MaterialTheme.colorScheme.error) }
                    old == null || changed -> TextButton(onClick = {
                        preview = null; change("插件已${if (old == null) "安装" else "更新"}，可在 MCP 中检查服务。") { mcps.changePlugin(old, candidate) }
                    }) { Text(if (old == null) "安装并启用" else "更新插件") }
                    else -> TextButton(onClick = {
                        preview = null; change(if (old.active) "插件已停用" else "插件已启用") { mcps.changePlugin(old, old.item, !old.active) }
                    }) { Text(if (old.active) "停用" else "启用") }
                }
            },
            dismissButton = {
                Row {
                    if (!p.remove && old != null) TextButton(onClick = { preview = Preview(installed = old, plugin = old.item, remove = true) }) {
                        Text("卸载", color = MaterialTheme.colorScheme.error)
                    }
                    TextButton(onClick = { preview = null }) { Text("关闭") }
                }
            })
    }
}

@Composable private fun Caption(text: String) {
    Text(text, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
}

@Composable private fun ExtensionRow(name: String, description: String, plugin: Boolean, label: String, enabled: Boolean, click: () -> Unit) {
    Surface(onClick = click, enabled = enabled, shape = RoundedCornerShape(18.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow, modifier = Modifier.fillMaxWidth()) {
        Row(Modifier.padding(14.dp), horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(if (plugin) Icons.Outlined.Extension else Icons.Outlined.Description, null,
                tint = if (plugin) MaterialTheme.colorScheme.tertiary else MaterialTheme.colorScheme.primary)
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(name, fontWeight = FontWeight.SemiBold, maxLines = 2, overflow = TextOverflow.Ellipsis)
                Text(description, style = MaterialTheme.typography.bodySmall, maxLines = 3, overflow = TextOverflow.Ellipsis,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Text(label, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
        }
    }
}

@Composable private fun SkillPreview(s: SkillListing) {
    Caption("${s.repo} / ${s.path.ifBlank { "根目录" }}")
    Text("安装后技能指令可影响模型行为，附带脚本可能在日后被调用。请仅安装信任的内容。", color = MaterialTheme.colorScheme.error)
    val files = remember(s) { s.files.keys.sorted() }
    var file by remember(s) { mutableStateOf("SKILL.md") }
    var expanded by remember(s) { mutableStateOf(false) }
    TextButton(onClick = { expanded = !expanded }) { Text("${files.size} 个文件 · ${s.files.values.sumOf { it.size } / 1024} KiB · ${if (expanded) "收起" else "查看清单"}") }
    if (expanded) {
        LazyColumn(Modifier.fillMaxWidth().heightIn(max = 190.dp)) {
            items(files) { name -> TextButton(onClick = { file = name; expanded = false }) { Text(name) } }
        }
    }
    Caption(file)
    val text = remember(s, file) {
        val data = s.files.getValue(file)
        val n = minOf(data.size, 24576)
        if ((0 until n).any { data[it].toInt() == 0 }) "二进制文件 · ${data.size} 字节"
        else String(data, 0, n, Charsets.UTF_8) + if (n < data.size) "\n[预览已截断]" else ""
    }
    SelectionContainer { Text(text, style = MaterialTheme.typography.bodySmall) }
}

@Composable private fun PluginPreview(p: PluginListing, old: InstalledPlugin?, changed: Boolean, servers: List<MCPRepository.MCPServerConfig>) {
    Caption("${p.repo} / ${p.path} · ${p.version}")
    Text(p.description)
    if (changed) Text("原服务：\n" + old!!.item.servers.values.joinToString("\n"))
    Text("调用工具会将参数发送至下列第三方服务。只安装 HTTPS MCP 组件，不导入密钥、命令或 hooks。", color = MaterialTheme.colorScheme.error)
    SelectionContainer { Text(p.servers.map { "${it.key}\n${it.value}" }.joinToString("\n\n")) }
    if (servers.any { it.market == null && it.url in p.servers.values }) Caption("存在相同地址的手动配置。新插件独立注册，不会覆盖原配置。")
    if (old != null && !changed) Caption("已注册：" + old.members.joinToString { it.id })
}

@Composable private fun RepoDialog(tab: Int, base: Map<String, String>, active: String, choose: (String) -> Unit, close: () -> Unit) {
    val prefs = LocalContext.current.getSharedPreferences("extension_repos_v1", Context.MODE_PRIVATE)
    val key = if (tab == 0) "skills" else "plugins"
    var saved by remember { mutableStateOf(prefs.getStringSet(key, emptySet()).orEmpty().toSet()) }
    var name by remember { mutableStateOf("") }
    var error by remember { mutableStateOf("") }
    fun persist(set: Set<String>) {
        saved = set
        prefs.edit().putStringSet(key, set).apply()
    }
    AlertDialog(onDismissRequest = close, title = { Text(if (tab == 0) "技能源" else "插件源") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Caption(if (tab == 0) "读取默认分支中包含 SKILL.md 的目录。公开仓库的 ZIP 须小于 16 MiB。" else
                    "从 .claude-plugin/marketplace.json 读取同仓插件目录，提取 .mcp.json 中的远程服务。")
                OutlinedTextField(value = name, onValueChange = { name = it.take(200); error = "" },
                    singleLine = true, isError = error.isNotEmpty(), label = { Text("GitHub 地址或 owner/repo") })
                if (error.isNotBlank()) Text(error, color = MaterialTheme.colorScheme.error)
                for (repo in base.keys + saved.sorted()) {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        TextButton(onClick = { choose(repo) }, modifier = Modifier.weight(1f)) {
                            Text((if (active == repo) "✓  " else "") + repo)
                        }
                        if (repo !in base) IconButton(onClick = {
                            persist(saved - repo)
                            if (repo == active) choose(base.keys.first())
                        }) { Icon(Icons.Outlined.Delete, "移除仓库 $repo，不卸载扩展") }
                    }
                }
            }
        }, confirmButton = {
            TextButton(onClick = {
                val value = name.trim().removePrefix("https://github.com/").trimEnd('/').removeSuffix(".git")
                if (!Regex("[a-zA-Z0-9][a-zA-Z0-9-]{0,38}/[a-zA-Z0-9_.-]{1,100}").matches(value) || value.substringAfter('/').all { it == '.' }) {
                    error = "请填写公开仓库，如 owner/repo，不含分支或路径。"
                } else if (saved.size >= 24 && value !in saved && value !in base) {
                    error = "最多保留 24 个自定义仓库。"
                } else {
                    if (value !in base) persist(saved + value)
                    choose(value)
                }
            }, enabled = name.isNotBlank()) { Text("添加并打开") }
        }, dismissButton = { TextButton(onClick = close) { Text("关闭") } })
}
