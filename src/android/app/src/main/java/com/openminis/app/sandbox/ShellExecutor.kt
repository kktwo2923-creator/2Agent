package com.openminis.app.sandbox

import android.content.Context
import java.util.concurrent.ConcurrentHashMap

/** Legacy API with no session parameter; use the global terminal workspace. */
object ShellExecutor {
    data class ShellResult(val output: String, val exitCode: Int, val durationMs: Long)

    private val running = ConcurrentHashMap.newKeySet<FreshProcessShell>()
    val currentProcess: Process? get() = running.firstNotNullOfOrNull { it.currentProcess }

    suspend fun execute(
        context: Context,
        command: String,
        timeout: Long = 600_000L,
        environment: Map<String, String> = emptyMap(),
        lineCallback: ((String) -> Unit)? = null,
    ): ShellResult {
        val start = System.nanoTime()
        val app = context.applicationContext
        val shell = FreshProcessShell(app, "terminal")
        running.add(shell)
        try {
            PRootKernel.boot(app)
            val (out, exit) = shell.execute(command, timeout, environment, lineCallback)
            return ShellResult(out.trimEnd(), exit, (System.nanoTime() - start) / 1_000_000)
        } finally {
            running.remove(shell)
        }
    }

    fun destroyCurrent() {
        ArrayList(running).forEach { it.stop() }
    }
}
