package com.openminis.app.ui.sandbox

import android.content.Intent
import android.os.Build
import android.net.Uri
import android.provider.Settings
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.openminis.app.sandbox.HostPaths
import com.openminis.app.sandbox.CoreSandbox
import com.openminis.app.ui.settings.SettingsScaffold
import com.openminis.app.ui.settings.SettingsSection
import com.openminis.app.ui.settings.SettingsRow
import kotlinx.coroutines.*
import java.util.concurrent.TimeUnit

/** Old deep links land here as well. No installer, reinstall, or destructive reset. */
@Composable
fun RootfsManagementScreen(onBack:()->Unit,onBrowseFiles:()->Unit,onMirrorCategoryClick:(MirrorCategory)->Unit = {}) {
    val ctx = LocalContext.current
    val scope=rememberCoroutineScope()
    val owner=LocalLifecycleOwner.current
    var access by remember { mutableStateOf(HostPaths.hasAccess(ctx)) }
    var testing by remember { mutableStateOf(false) }
    var result by remember { mutableStateOf("验证 Root 握手、降权后的 Shell 和工作目录，不调用模型。") }
    DisposableEffect(owner) {
        val watcher=LifecycleEventObserver { _,event -> if(event==Lifecycle.Event.ON_RESUME) access=HostPaths.hasAccess(ctx) }
        owner.lifecycle.addObserver(watcher)
        onDispose { owner.lifecycle.removeObserver(watcher) }
    }
    SettingsScaffold(title="手机工作目录",onBack=onBack) {
        SettingsSection(header="工作文件",footer="每段对话使用独立目录。权限变更仅影响新对话，之前的文件不会被自动迁移或删除。") {
            SettingsRow(title=if(access) "文档 · 2Agent" else "应用专属目录",subtitle=HostPaths.preferred(ctx).absolutePath,onClick=onBrowseFiles)
            SettingsRow(title="管理所有文件访问权限",subtitle=if(access) "已允许 · 新对话使用 Documents/2Agent" else "未允许 · 新对话使用应用专属文件夹",showDivider=false,onClick={
                val uri=Uri.parse("package:${ctx.packageName}")
                val action=if(Build.VERSION.SDK_INT>=30) Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION else Settings.ACTION_APPLICATION_DETAILS_SETTINGS
                runCatching { ctx.startActivity(Intent(action,uri)) }.onFailure { runCatching {ctx.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,uri))} }
            })
        }
        SettingsSection(header="命令与终端",footer="Root 仅用于建立 Chroot，随后以应用身份工作。授权失败时停止，不切换到其他环境。") {
            SettingsRow(title="Android Chroot",subtitle="/system/bin/sh · 系统工具")
            SettingsRow(title=if(testing) "正在检测…" else "检测运行环境",subtitle=result,showDivider=false,onClick={
                if(!testing) {
                    testing=true
                    scope.launch {
                        try {
                            result=withContext(Dispatchers.IO) {
                                val proc=CoreSandbox.start(ctx,"selfcheck","test -r . && /system/bin/id -u && pwd && if test -w .; then echo rw; else echo ro; fi")
                                try {
                                    if(!proc.waitFor(10,TimeUnit.SECONDS)) throw java.util.concurrent.TimeoutException()
                                    if(proc.exitValue()!=0) throw com.openminis.app.sandbox.ChrootFailure("FS-05", "Root 已确认，Shell 未完成工作区检查（${proc.exitValue()}）")
                                    val lines=proc.inputStream.bufferedReader().readLines()
                                    check(lines.firstOrNull()?.trim()?.toIntOrNull()==android.os.Process.myUid())
                                    check(lines.size==3 && lines[1]==HostPaths.workspace(ctx,"selfcheck").absolutePath && lines[2] in setOf("ro","rw"))
                                    val mode=(proc as? com.openminis.app.sandbox.GuestProcess)?.backend ?: "Chroot"
                                    val accessMode = if (lines.last()=="rw") "目录可写" else "目录只读"
                                    "Root 已确认 · $mode · 应用 UID ${lines.first()} · $accessMode"
                                } finally { proc.destroyForcibly() }
                            }
                        } catch (e:CancellationException){ throw e }
                        catch (e:Exception){result=com.openminis.app.sandbox.launchIssue(e)}
                        finally {testing=false}
                    }
                }
            })
        }
    }
}
