package com.openminis.app.ui.chat

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import kotlinx.coroutines.CancellationException

@Composable
internal fun CorePicker(vm: ChatViewModel, onClose: () -> Unit) {
    val active by vm.chatCore.collectAsState()
    val streaming by vm.isStreaming.collectAsState()
    val scope = rememberCoroutineScope()
    var testing by remember(vm) { mutableStateOf(false) }
    var report by remember(vm) { mutableStateOf("") }
    val compacting by vm.isCompacting.collectAsState()
    val running = streaming || testing || compacting
    var next by remember(vm) { mutableStateOf(active) }
    AlertDialog(
        onDismissRequest = onClose,
        title = { Text("核心与运行环境") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Text("当前对话", style=MaterialTheme.typography.labelLarge, color=MaterialTheme.colorScheme.primary)
                Column(Modifier.selectableGroup()) {
                    ChatCore.entries.forEach { item ->
                        Row(Modifier.fillMaxWidth().heightIn(min=60.dp).selectable(
                            selected=next==item, enabled=!running, role=Role.RadioButton, onClick={ next=item }),
                            verticalAlignment=Alignment.CenterVertically) {
                            RadioButton(next==item, onClick=null, enabled=!running)
                            Spacer(Modifier.width(14.dp))
                            Column {
                                Text(item.label, style=MaterialTheme.typography.titleSmall)
                                Text(when(item) {
                                    ChatCore.MINIS -> "原生循环 · 支持并行工具"
                                    ChatCore.FREEHAND -> "自主执行 · 可折叠本轮旧工具输出"
                                    ChatCore.PI -> "工程协作 · 定位、精改与验证"
                                }, style=MaterialTheme.typography.bodySmall)
                            }
                        }
                    }
                }
                HorizontalDivider(Modifier.padding(vertical=10.dp))
                Text("Android Chroot",style=MaterialTheme.typography.titleSmall)
                Text("命令、终端和外部核心均需 Root 授权。使用手机工作目录，不再安装系统镜像。",style=MaterialTheme.typography.bodySmall)
                if (!vm.isDraftSession || !vm.currentSessionId.startsWith("__new__")) {
                    var location by remember(vm) { mutableStateOf("") }
                    LaunchedEffect(vm.currentSessionId) {
                        location = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                            com.openminis.app.sandbox.HostPaths.workspace(vm.context,vm.currentSessionId).absolutePath
                        }
                    }
                    if(location.isNotEmpty()) androidx.compose.foundation.text.selection.SelectionContainer { Text(location,style=MaterialTheme.typography.bodySmall) }
                }
                Column {
                    TextButton(enabled=!running, onClick={
                        testing = true
                        report = ""
                        scope.launch {
                            try {
                                for (core in listOf(ChatCore.FREEHAND, ChatCore.PI)) {
                                    val result = try {
                                        val backend = CoreRun(vm.context, vm.currentSessionId.takeUnless { it.startsWith("__new__") } ?: "selfcheck", core).selfCheck()
                                        "通过 · $backend"
                                    } catch (e: CancellationException) { throw e }
                                    catch (e: Exception) { com.openminis.app.sandbox.launchIssue(e) }
                                    report += "${core.label}：$result\n"
                                    if (result.startsWith("SU-")) {
                                        report += "未重复请求授权。"
                                        break
                                    }
                                }
                            } finally { testing = false }
                        }
                    }) { Text(if(testing) "检测中…" else "自检双核心（不调用模型）") }
                    if(report.isNotEmpty()) Text(report.trim(), style=MaterialTheme.typography.bodySmall)
                }
                Spacer(Modifier.height(12.dp))
                Text(if(streaming || compacting) "请等当前任务结束后再切换。" else "切换时同步更换执行指令，沿用历史、人格、模型、技能和工作区。",style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.primary)
            }
        },
        confirmButton = { TextButton(enabled=!running,onClick={ if(vm.saveChatCore(next,true)) onClose() }) { Text("应用") } },
        dismissButton = { TextButton(onClick=onClose) { Text("取消") } }
    )
}
