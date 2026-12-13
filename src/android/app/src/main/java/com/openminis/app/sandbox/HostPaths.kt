package com.openminis.app.sandbox

import android.content.Context
import android.os.Build
import android.os.Environment
import android.system.Os
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/** Physical phone workspaces. No user filesystem is copied, mounted or removed.
 * Pin the first successful location per session: granting permission must
 * never make an existing conversation appear empty. */
object HostPaths {
    @Volatile private var app: Context? = null
    private val safeId = Regex("[A-Za-z0-9_-][A-Za-z0-9._-]{0,127}")
    private val chosen = ConcurrentHashMap<String, File>()
    private val alias = Regex("(?<![a-zA-Z0-9_./-])/var/minis/(workspace|attachments|offloads|browser|memory|skills|mcp-servers|docs|shared)(?![a-zA-Z0-9_.-])")
    private val mount = Regex("(?<![a-zA-Z0-9_./-])/var/minis/mounts/([a-zA-Z0-9_.-]+)")
    fun init(context: Context) { app = context.applicationContext }
    fun publicRoot() = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOCUMENTS), "2Agent")
    fun hasAccess(context: Context) = if(Build.VERSION.SDK_INT >= 30) Environment.isExternalStorageManager() else
        context.checkSelfPermission(android.Manifest.permission.WRITE_EXTERNAL_STORAGE) == android.content.pm.PackageManager.PERMISSION_GRANTED
    fun preferred(ctx: Context): File = if (hasAccess(ctx)) publicRoot() else
        File(ctx.getExternalFilesDir(Environment.DIRECTORY_DOCUMENTS) ?: ctx.filesDir, "2Agent")
    fun workspace(ctx: Context, sessionId: String): File {
        require(safeId.matches(sessionId)) { "Invalid workspace id" }
        val key = "${ctx.filesDir}:$sessionId"
        chosen[key]?.let { return it }
        return synchronized(chosen) {
            chosen[key] ?: run {
                val legacy = File(ctx.filesDir, "minis-sessions/$sessionId/workspace")
                val external = File(ctx.getExternalFilesDir(Environment.DIRECTORY_DOCUMENTS) ?: ctx.filesDir, "2Agent/$sessionId")
                val shared = File(publicRoot(), sessionId)
                val prefs = ctx.getSharedPreferences("phone_workspaces_v1", 0)
                val path = when (prefs.getString(sessionId, null)) {
                    "shared" -> shared
                    "external" -> external
                    "private" -> legacy
                    else -> when {
                        legacy.isDirectory && !java.nio.file.Files.isSymbolicLink(legacy.toPath()) -> legacy
                        hasAccess(ctx) && (shared.isDirectory || shared.mkdirs()) -> shared
                        external.isDirectory || external.mkdirs() -> external
                        else -> legacy
                    }
                }
                if (!path.exists()) path.mkdirs()
                if (path.isDirectory) {
                    val type = when(path) { shared -> "shared"; external -> "external"; else -> "private" }
                    prefs.edit().putString(sessionId, type).apply()
                    // Compatibility for readers indexed against the old app-private path.
                    // SessionStorage never follows symlinks when deleting a conversation.
                    if(path != legacy) runCatching {
                        legacy.parentFile?.mkdirs()
                        if (!java.nio.file.Files.exists(legacy.toPath(),java.nio.file.LinkOption.NOFOLLOW_LINKS))
                            Os.symlink(path.absolutePath,legacy.absolutePath)
                    }
                    chosen[key]=path
                }
                path
            }
        }
    }
    internal fun forFiles(files:File, sid:String):File {
        val ctx=app
        return if(ctx!=null && ctx.filesDir==files && safeId.matches(sid)) workspace(ctx,sid)
            else File(files,"minis-sessions/$sid/workspace")
    }
    fun rewrite(context:Context, sessionId:String, command:String):String {
        if (!command.contains("/var/minis/")) return command
        val text=alias.replace(command) { m ->
            val dir=m.groupValues[1]
            (if (dir in SessionMounts.SESSION_SUBDIRS) SessionMounts.sessionDir(context.filesDir,sessionId,dir)
             else File(context.filesDir,"minis-global/$dir")).absolutePath
        }
        if (!text.contains("/var/minis/mounts/")) return text
        return mount.replace(text) { m ->
            val path = PRootKernel.bindMounts[m.value]
            if (path!=null && path.all { it.isLetterOrDigit() || it in "/._-" }) path else m.value
        }
    }
    fun env(context:Context,sessionId:String):Map<String,String> {
        val dir=workspace(context,sessionId)
        val tools=RootfsManager.getInstance(context).rootfsDir
        val home=File(tools,"home"); val tmp=File(tools,"tmp")
        val bin=HostCommands.directory(context)
        return mapOf("HOME" to home.absolutePath,"TMPDIR" to tmp.absolutePath,
            "PATH" to "${bin.absolutePath}:${AgentRuntime.toolDir(context).absolutePath}:/system/bin:/system/xbin:/vendor/bin",
            "MINIS_CHAT_SESSION_ID" to sessionId, "MINIS_WORKSPACE" to dir.absolutePath,
            "MINIS_NATIVE_SOCKET" to NativeOffloadServer.socketName,
            "MINIS_CLI" to bin.parentFile!!.absolutePath,
            "SSL_CERT_FILE" to File(bin.parentFile,"ca.pem").absolutePath,
            "MINIS_SESSION_DIR" to File(context.filesDir,"minis-sessions/$sessionId").absolutePath,
            "MINIS_MCP_DIR" to File(context.filesDir,"minis-global/mcp-servers").absolutePath,
            "MINIS_SHARED" to File(context.filesDir,"minis-global/shared").absolutePath,
            "ANDROID_ROOT" to "/system", "ANDROID_DATA" to "/data", "EXTERNAL_STORAGE" to Environment.getExternalStorageDirectory().absolutePath,
            "LANG" to "C.UTF-8", "TERM" to "dumb", "NO_COLOR" to "1", "PYTHONDONTWRITEBYTECODE" to "1", "BROWSER" to "minis-open")
    }
}
