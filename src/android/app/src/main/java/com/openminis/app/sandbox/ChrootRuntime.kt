package com.openminis.app.sandbox

import android.content.Context
import android.net.LocalServerSocket
import android.net.LocalSocket
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.system.Os
import android.system.OsConstants
import android.system.StructPollfd
import android.util.Log
import com.openminis.app.fileguard.FileGuardSettings
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.File
import java.io.IOException
import java.util.UUID
import java.util.concurrent.TimeUnit

/** The only privilege boundary is the installed, static native helper. */
internal class ChrootFailure(val stage: String, description: String, cause: Throwable? = null) :
    IOException("$stage · $description", cause)

internal fun launchIssue(error: Throwable): String = when(error) {
    is ChrootFailure -> error.message ?: error.stage
    is java.util.concurrent.TimeoutException -> "IO-02 · 进程响应超时"
    else -> "RUN-01 · 运行时初始化或通信失败（${error.javaClass.simpleName}）"
}

internal object ChrootRuntime {
    private const val TAG = "MinisChroot"
    private const val HELPER = "libminischroot.so"
    private val atom = Regex("[A-Za-z0-9_-][A-Za-z0-9._-]{0,127}")
    private val installed = Regex("/data/(?:app|app-private)/[A-Za-z0-9._=+~/-]+/lib/arm64/$HELPER")
    internal fun validId(id: String) = atom.matches(id)
    const val UNAVAILABLE = "Android Chroot setup failed before command submission."

    /** Recreate per-session paths as the app, never via su. */
    fun workspace(context: Context, id: String): File {
        require(validId(id))
        val dir = HostPaths.workspace(context, id)
        if (!dir.isAbsolute || !dir.isDirectory || !dir.canRead() || !dir.canExecute() ||
            java.nio.file.Files.isSymbolicLink(dir.toPath())) throw ChrootFailure("FS-01", "应用无法进入当前工作目录，请检查存储权限")
        if (SessionMounts.build(context.filesDir, id).skipped.isNotEmpty())
            throw ChrootFailure("FS-03", "无法准备会话文件夹")
        return dir
    }

    /** Only a non-core shell inherits the user's enabled variables. No user value
     * can redirect the session identifier, workspace or app command channel. */
    fun environment(context: Context, owner: String, id: String, extra: Map<String, String>): MutableMap<String, String> {
        val host = HostPaths.env(context, owner)
        val env = LinkedHashMap(host)
        env.putAll(PRootKernel.customEnvironment)
        env["TZ"] = PRootKernel.posixTz()
        env.putAll(com.openminis.app.network.NetworkShellEnvironment.proxyVariables())
        env.putAll(extra)
        for ((key, v) in host) if (key.startsWith("MINIS_")) env[key] = v
        env["MINIS_CHAT_SESSION_ID"] = id
        return env
    }

    /** Protect the same app-private folders as before; no advisory env switch. */
    private fun readOnly(context: Context): Int {
        val prefs = FileGuardSettings.prefs(context)
        val keys = mapOf(0 to FileGuardSettings.KEY_WORKSPACE, 4 to FileGuardSettings.KEY_SHARED,
            5 to FileGuardSettings.KEY_MEMORY, 6 to FileGuardSettings.KEY_SKILLS, 7 to FileGuardSettings.KEY_MCP_SERVERS)
        return keys.entries.sumOf { (i, k) -> if (FileGuardSettings.isOn(prefs, k)) 1 shl i else 0 }
    }

    /** The UID-dropped supervisor receives this length-framed UTF-8 payload. */
    internal fun frame(command: String, env: Map<String, String>, cwd: File): ByteArray {
        val bytes = ByteArrayOutputStream()
        val out = DataOutputStream(bytes)
        fun put(s: String) {
            require(s.length < 131072 && '\u0000' !in s)
            val b = s.toByteArray(Charsets.UTF_8)
            require(b.size < 131072 && bytes.size() + b.size + 4 < 512 * 1024)
            out.writeInt(b.size)
            out.write(b)
        }
        require(cwd.isAbsolute && cwd.path.toByteArray().size < 4096)
        put(cwd.path)
        put(command)
        require(env.size <= 1024)
        for ((key, value) in env) {
            require(key.isNotEmpty() && '=' !in key)
            put("$key=$value")
        }
        put("")
        out.writeByte('!'.code) // final byte authorizes this command, exactly once
        return bytes.toByteArray()
    }

    fun prepare(
        context: Context, id: String, cwd: File, core: Boolean = false, tty: Boolean = false,
        stopped: () -> Boolean = { false },
    ): GuestProcess {
        require(validId(id) && !(core && tty))
        check(cwd == HostPaths.workspace(context, id))
        val pkg = context.packageName
        val helper = File(context.applicationInfo.nativeLibraryDir, HELPER)
        if (!validId(pkg) || !installed.matches(helper.path) || !helper.canExecute() || helper.canWrite() ||
            helper.canonicalPath != helper.path || !helper.isFile)
            throw ChrootFailure("BIN-01", "安装目录中的 Chroot 助手不可用")
        val uid = android.os.Process.myUid()
        check(uid % 100000 in 10000..19999)
        val base = "/data/user/${uid / 100000}/$pkg/files"
        check(context.filesDir.path == base || (uid < 100000 && context.filesDir.path == "/data/data/$pkg/files"))
        val local = cwd == File(context.filesDir, "minis-sessions/$id/workspace")
        val mask = readOnly(context)
        val policy = StoragePlan.encode(if (!local && (mask and 1) != 0) cwd.path else null,
            PRootKernel.mountedFoldersStore?.entries?.value.orEmpty().mapNotNull { entry ->
                entry.resolvedHostPath?.takeIf { !entry.effectiveWritable || entry.confirmDestructive }
            })
        val name = "minis-chroot-" + UUID.randomUUID()
        val mode = if (tty) 2 else if (core) 1 else 0
        // No command, user environment, workspace path or secrets in the su shell.
        val line = "exec '${helper.path}' '$name' '$pkg' '$id' $mode $mask ${if (local) 1 else 0}"
        val pb = ProcessBuilder("su", "-c", line).directory(File("/"))
            .redirectInput(ProcessBuilder.Redirect.from(File("/dev/null")))
            .redirectOutput(ProcessBuilder.Redirect.to(File("/dev/null")))
            .redirectError(ProcessBuilder.Redirect.to(File("/dev/null")))
        pb.environment().clear()
        pb.environment()["PATH"] = "/system/bin:/system/xbin:/sbin:/vendor/bin"
        var proc: Process? = null
        var socket: LocalSocket? = null
        var phase = "IPC-01"
        try {
            LocalServerSocket(name).use { server ->
                check(!stopped())
                phase = "SU-01"
                val su = SpawnSignalMask.start(pb)
                proc = su
                val poll = StructPollfd().apply {
                    fd = server.fileDescriptor
                    events = OsConstants.POLLIN.toShort()
                }
                phase = "SU-02"
                val limit = SystemClock.elapsedRealtime() + 20000
                while (!stopped() && su.isAlive && SystemClock.elapsedRealtime() < limit) {
                    if (Os.poll(arrayOf(poll), 100) <= 0) continue
                    socket = server.accept()
                    break
                }
            }
            val conn = socket ?: if (proc?.isAlive == true) {
                throw ChrootFailure("SU-02", "等待 su 启动超时，请确认授权弹窗")
            } else {
                val status = runCatching { proc?.exitValue() }.getOrNull()
                throw ChrootFailure("SU-03", "su 或助手提前退出（${status ?: "?"}），未确认 Root 状态")
            }
            phase = "IPC-02"
            if (conn.peerCredentials.uid != 0) throw ChrootFailure("SU-04", "助手未以 Root 身份连接")
            conn.soTimeout = 6000
            phase = "NS-01"
            if (conn.inputStream.read() != 'G'.code) throw ChrootFailure("NS-01", "Root 已确认，挂载空间初始化失败")
            phase = "FS-02"
            conn.outputStream.write(policy)
            val tag = conn.inputStream.read()
            if (tag == 'X'.code) throw ChrootFailure("FS-02", "系统未能建立受保护目录的只读视图，命令未执行")
            if (tag != 'L'.code && tag != 'R'.code && tag != 'M'.code) throw ChrootFailure("NS-01", "Root 已确认，Chroot 挂载、降权或系统 Shell 初始化失败")
            check(!stopped())
            phase = "IPC-03"
            return GuestProcess.create(checkNotNull(proc), conn, core, tty).also { it.nativePid = tag == 'R'.code; it.storageLimited = tag == 'L'.code }
        } catch (e: Exception) {
            runCatching { socket?.close() }
            runCatching { proc?.destroyForcibly() }
            val failure = if (e is ChrootFailure) e else ChrootFailure(phase,when(phase) {
                "SU-01" -> "无法启动 su 程序"
                "SU-02" -> "未收到助手连接，Root 状态未知"
                "NS-01" -> "Root 已确认，Chroot 初始化未完成"
                "FS-02" -> "未完成目录保护握手，命令未执行"
                "IPC-03" -> "Root 已确认，终端或标准流握手失败"
                else -> "本地通信初始化失败"
            },e)
            Log.i(TAG, "stage=${failure.stage} exception=${e.javaClass.simpleName}")
            throw failure
        }
    }

}

/** SCM_RIGHTS makes stdin/out/err independent of su's PTY, prompts, logging and buffering.
 * Closing the control connection kills init and thus the whole private PID namespace. */
internal class GuestProcess private constructor(
    private val su: Process,
    private val socket: LocalSocket,
    private val stdin: java.io.OutputStream,
    private val stdout: java.io.InputStream,
    private val stderr: java.io.InputStream,
    val master: ParcelFileDescriptor? = null,
) : Process() {
    companion object {
        fun create(su: Process, socket: LocalSocket, core: Boolean, tty: Boolean): GuestProcess {
            val owned = mutableListOf<ParcelFileDescriptor>()
            fun pipe() = ParcelFileDescriptor.createPipe().also { owned.addAll(it) }
            try {
                if (tty) {
                    val tag = ByteArray(1)
                    check(socket.inputStream.read(tag) == 1 && tag[0] == 'T'.code.toByte())
                    val fds = checkNotNull(socket.ancillaryFileDescriptors)
                    val fd = try {
                        ParcelFileDescriptor.dup(fds.single()).also { owned.add(it) }
                    } finally {
                        fds.forEach { runCatching { Os.close(it) } }
                    }
                    check(Os.isatty(fd.fileDescriptor) && socket.inputStream.read() == 'F'.code)
                    val child = GuestProcess(su, socket, su.outputStream, su.inputStream, su.errorStream, fd)
                    owned.clear()
                    return child
                }
                val merge = !core
                val input = if (core) pipe() else null
                val output = pipe()
                val errors = if (merge) output else pipe()
                val inFd = input?.get(0) ?: ParcelFileDescriptor.open(File("/dev/null"), ParcelFileDescriptor.MODE_READ_ONLY)
                    .also { owned.add(it) }
                socket.setFileDescriptorsForSend(arrayOf(inFd.fileDescriptor, output[1].fileDescriptor, errors[1].fileDescriptor))
                socket.outputStream.write('P'.code)
                socket.setFileDescriptorsForSend(null)
                check(socket.inputStream.read() == 'F'.code)
                val child = GuestProcess(su, socket,
                    input?.let { ParcelFileDescriptor.AutoCloseOutputStream(it[1]) } ?: su.outputStream,
                    ParcelFileDescriptor.AutoCloseInputStream(output[0]),
                    if (merge) su.errorStream else ParcelFileDescriptor.AutoCloseInputStream(errors[0]))
                inFd.close()
                output[1].close()
                if (!merge) errors[1].close()
                owned.clear()
                return child
            } finally {
                owned.forEach { runCatching { it.close() } }
            }
        }
    }

    internal var nativePid: Boolean = false
    internal var storageLimited: Boolean = false
    internal val backend: String get() = if (storageLimited) "Chroot · 外部存储只读" else if (nativePid) "Chroot" else "Chroot · 兼容模式"

    /** No retry on any error here, even EPIPE: delivery could already have occurred. */
    fun submit(payload: ByteArray): GuestProcess {
        try {
            socket.outputStream.write(payload)
            when (socket.inputStream.read()) {
                'C'.code -> return this
                'W'.code -> throw ChrootFailure("FS-04", "Root 已确认，应用身份无法进入工作目录")
                else -> throw ChrootFailure("IPC-04", "未收到启动确认，未重试")
            }
        } catch (e: Exception) {
            destroy()
            if(e is ChrootFailure) throw e
            throw ChrootFailure("IPC-04", "未收到启动确认，未重试",e)
        }
    }
    override fun getOutputStream() = stdin
    override fun getInputStream() = stdout
    override fun getErrorStream() = stderr
    override fun isAlive() = su.isAlive
    override fun waitFor() = su.waitFor().also { release() }
    override fun waitFor(timeout: Long, unit: TimeUnit) = su.waitFor(timeout, unit).also { if (it) release() }
    override fun exitValue() = su.exitValue().also { release() }
    private fun release() {
        runCatching { socket.shutdownOutput() }
        runCatching { socket.close() }
    }
    override fun destroy() {
        release()
        runCatching { su.destroyForcibly() }
        runCatching { master?.close() }
        listOf(stdin, stdout, stderr).forEach { runCatching { it.close() } }
    }
    override fun destroyForcibly(): Process = apply { destroy() }
}
