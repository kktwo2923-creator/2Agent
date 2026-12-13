package com.openminis.app.sandbox

import android.content.Context
import kotlinx.coroutines.runBlocking

/** Blocking API for host-generated absolute commands. The caller owns three
 * independent pipes; drain stderr concurrently and destroy on cancellation. */
object CoreSandbox {
    @JvmStatic
    fun start(context: Context, sessionId: String, command: String): Process {
        require(ChrootRuntime.validId(sessionId) && command.isNotBlank() && '\u0000' !in command)
        val app = context.applicationContext
        if (!PRootKernel.isBooted) runBlocking { PRootKernel.boot(app) }
        val owner = ExecutionCoordinator.mountedSessionIdFor(sessionId)
        val cwd = ChrootRuntime.workspace(app, owner)
        val env = environment(sessionId, HostPaths.env(app, owner))
        val payload = ChrootRuntime.frame(command, env, cwd)
        return ChrootRuntime.prepare(app, owner, cwd, core = true).submit(payload)
    }

    // Closed allowlist: never include app IPC, proxy, repository or model secrets.
    internal fun environment(id: String, host: Map<String, String>) = host.filterKeys {
        it in setOf("HOME", "PATH", "TMPDIR", "LANG", "MINIS_WORKSPACE", "ANDROID_ROOT", "ANDROID_DATA")
    } + mapOf("MINIS_CHAT_SESSION_ID" to id, "TERM" to "dumb", "NO_COLOR" to "1", "PYTHONDONTWRITEBYTECODE" to "1")
}
