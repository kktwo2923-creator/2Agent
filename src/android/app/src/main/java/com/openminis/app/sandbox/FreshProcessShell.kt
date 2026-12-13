package com.openminis.app.sandbox

import android.content.Context
import android.util.Log
import java.io.InputStreamReader
import java.nio.charset.StandardCharsets
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** One invocation, one Android shell, one control socket. Never signal a host
 * pid based on guest output, and never repeat a command after an error. */
internal class FreshProcessShell(
    private val context: Context,
    private val sessionId: String,
    private val owner: String = sessionId,
) {
    @Volatile private var stopped = false
    @Volatile private var live: Process? = null
    val currentProcess get() = live
    @Volatile var outputChars: Long = 0L
        private set

    suspend fun execute(
        command: String,
        timeout: Long,
        envVars: Map<String, String> = emptyMap(),
        lineCallback: ((String) -> Unit)? = null,
    ): Pair<String, Int> = withContext(Dispatchers.IO) {
        fun cancelled() = stopped || !isActive
        if (cancelled()) return@withContext "[Cancelled]" to CANCELLED_EXIT
        val output = HeadTailCapture()
        val lines = lineCallback?.let { ShellLineFeeder(callback = it) }
        val timedOut = AtomicBoolean()
        val completed = AtomicBoolean()
        val process = try {
            require(ChrootRuntime.validId(sessionId))
            val cwd = ChrootRuntime.workspace(context, owner)
            val env = ChrootRuntime.environment(context, owner, sessionId, envVars)
            val payload = ChrootRuntime.frame(HostPaths.rewrite(context, owner, command), env, cwd)
            val guest = ChrootRuntime.prepare(context, owner, cwd, stopped = ::cancelled)
            live = guest // Publish BEFORE sending anything executable.
            if (cancelled()) {
                guest.destroy()
                live = null
                return@withContext "[Cancelled]" to CANCELLED_EXIT
            }
            guest.submit(payload)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val submitted = live != null
            live = null
            if (cancelled()) return@withContext "[Cancelled]" to CANCELLED_EXIT
            Log.w(TAG, "Shell setup failed (${e.javaClass.simpleName})")
            val message = when {
                e is ChrootFailure -> e.message
                submitted -> "Chroot: delivery uncertain; not retried."
                e is IllegalArgumentException -> "Invalid command, session or environment."
                else -> ChrootRuntime.UNAVAILABLE
            }
            return@withContext "[$message]" to 125
        }

        // Cancellation cannot by itself wake a blocking pipe read. Closing the
        // control socket stops the private PID namespace and all pipe writers.
        val watchdog = launch(Dispatchers.IO, start = CoroutineStart.UNDISPATCHED) {
            try {
                delay(timeout)
                timedOut.set(true)
            } finally {
                if (!completed.get()) process.destroyForcibly()
            }
        }
        val exitCode = try {
            val buf = CharArray(8192)
            InputStreamReader(process.inputStream, StandardCharsets.UTF_8).use { stream ->
                while (true) {
                    val n = stream.read(buf)
                    if (n < 0) break
                    val text = String(buf, 0, n)
                    output.append(text)
                    lines?.feed(text)
                }
            }
            lines?.flush()
            if (process.waitFor(2, TimeUnit.SECONDS)) process.exitValue() else 125
        } catch (e: CancellationException) {
            throw e
        } catch (_: OutOfMemoryError) {
            return@withContext outputOverflowNotice(output.length) to OUTPUT_OVERFLOW_EXIT
        } catch (e: Exception) {
            if (!timedOut.get() && !stopped) output.append("\n[Chroot I/O failed; command not retried]")
            125
        } finally {
            completed.set(true)
            watchdog.cancel()
            process.destroy()
            live = null
            outputChars = output.length
        }
        fun notice(s: String) = if (output.isBlank()) s else output.append("\n$s").toString()
        when {
            stopped -> notice("[Cancelled]") to CANCELLED_EXIT
            timedOut.get() -> notice("[Command timed out after ${timeout / 1000}s]") to 124
            exitCode != 0 && output.toString().contains("Read-only file system", ignoreCase = true) ->
                notice("[目录只读] 受保护路径不允许 Shell 直接改写。请用 file_write / file_edit 申请覆盖，不要重复执行命令。") to exitCode
            else -> output.toString() to exitCode
        }
    }

    fun stop() {
        stopped = true
        val process = live ?: return
        kotlin.concurrent.thread(name = "FreshShellStop", isDaemon = true) {
            runCatching { process.destroyForcibly() }
        }
    }

    companion object {
        private const val TAG = "FreshProcessShell"
        const val OUTPUT_OVERFLOW_EXIT = -2
        const val CANCELLED_EXIT = 130
        fun outputOverflowNotice(chars: Long) =
            "[Output too large: the app ran out of memory after $chars characters of output and stopped the command. Redirect to a file or limit output.]"
    }
}
