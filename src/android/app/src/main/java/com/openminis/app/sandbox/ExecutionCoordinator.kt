package com.openminis.app.sandbox

import android.content.Context
import android.util.Log
import com.openminis.app.data.repository.EnvVarRepository
import kotlinx.coroutines.async
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.concurrent.ConcurrentHashMap

/** Independent Android chroot per invocation, including legacy debug callers. */
object ExecutionCoordinator {

    private const val TAG = "ExecutionCoordinator"

    data class CommandResult(
        val output: String,
        val exitCode: Int,
        val durationMs: Long,
        /**
         * [T-android-shell-process-budget] A <system-reminder> for the model
         * when the command waited in [GlobalShellThrottle]'s queue; null when
         * it started at once. Kept apart from [output] so the caller can put
         * it after everything else it appends (exit status, redaction).
         */
        val queueNote: String? = null,
    )

    // Retain the debug RPC ABI; a strategy request cannot enable a warm shell.
    internal var executionStrategy: ShellExecutionStrategy
        get() = ShellExecutionStrategy.FRESH_PROCESS
        set(@Suppress("UNUSED_PARAMETER") value) {}

    private lateinit var appContext: Context
    var envVarRepository: EnvVarRepository? = null
    private val freshShells = ConcurrentHashMap<String, MutableSet<FreshProcessShell>>()
    private fun newFreshShellSet(): MutableSet<FreshProcessShell> = ConcurrentHashMap.newKeySet()
    private val mountedSessionIds = ConcurrentHashMap<String, String>()
    fun mountedSessionIdFor(sessionId: String): String = mountedSessionIds[sessionId] ?: sessionId
    fun init(context: Context) { appContext = context.applicationContext }

    private suspend fun executeFresh(
        sessionId: String,
        command: String,
        timeout: Long,
        lineCallback: ((String) -> Unit)?,
        fsSessionId: String?,
        stopEpoch: Long,
        spawned: java.util.concurrent.atomic.AtomicBoolean,
    ): CommandResult {
        val startTime = System.currentTimeMillis()
        val owner = fsSessionId ?: sessionId
        val envVars = envVarRepository?.allAsDict().orEmpty()
        val shell = FreshProcessShell(appContext, sessionId, owner)
        freshShells.compute(sessionId) { _, existing ->
            (existing ?: newFreshShellSet()).also { it.add(shell) }
        }
        val (rawOutput, exitCode) = try {
            if (stoppedSince(sessionId, stopEpoch)) return notStarted(sessionId, "before dispatch")
            spawned.set(true)
            shell.execute(command, timeout, envVars, lineCallback)
        } finally {
            freshShells.computeIfPresent(sessionId) { _, set ->
                set.remove(shell)
                if (set.isEmpty()) null else set
            }
        }
        val durationMs = System.currentTimeMillis() - startTime
        // [FIX-261027-18] Already cut to the pre-sanitize size by the capture;
        // sanitize() would cut the head + marker + tail a second time.
        val sanitized = TerminalSanitizer.sanitizeCaptured(rawOutput)
        val truncated = TerminalSanitizer.truncateIfNeeded(sanitized)
        val output = if (exitCode != 0 && exitCode != 124) {
            ShellExitCode.ensureSuffix(truncated, exitCode)
        } else {
            truncated
        }
        return CommandResult(output = output, exitCode = exitCode, durationMs = durationMs)
    }

    suspend fun execute(
        sessionId: String,
        command: String,
        timeout: Long = 600_000L,
        lineCallback: ((String) -> Unit)? = null,
        /** [T-p2-shared-workspace] Session whose `/var/minis` dirs the shell
         *  binds (a helper's PARENT). The shell process itself stays keyed by
         *  [sessionId], so stop / cleanup never reach the parent's shell. */
        fsSessionId: String? = null,
        /**
         * [FIX-261025-05] The session's [stopEpoch] when the CALLER's tool call
         * began. A tool that waits before running its command (a `delay`
         * countdown, a bash install) passes the value it took at its start,
         * so a Stop during that wait still keeps the command from starting.
         * Null = taken here.
         */
        stopEpoch: Long? = null,
    ): CommandResult {
        // [FEAT-261121-06] The delete guard files this command's deletes under
        // one id (one question per command and folder) and, when the user
        // refused some, says so after the output - as the user's decision, so
        // the model does not read "Operation not permitted" as a permission
        // problem to work around. Ended in every case: a question still open
        // when the command returns is withdrawn.
        require(ChrootRuntime.validId(sessionId) && (fsSessionId == null || ChrootRuntime.validId(fsSessionId)))
        val guardCommand = com.openminis.app.fileguard.FileGuardWiring.commandWillStart(
            sessionId,
            ownProcess = true,
        )
        var guardNote: String? = null
        val result = try {
            executeGuarded(sessionId, command, timeout, lineCallback, fsSessionId, stopEpoch)
        } finally {
            guardNote = com.openminis.app.fileguard.FileGuardWiring.commandDidEnd(guardCommand)
        }
        val note = guardNote ?: return result
        return result.copy(output = if (result.output.isEmpty()) note else result.output + "\n\n" + note)
    }

    private suspend fun executeGuarded(
        sessionId: String,
        command: String,
        timeout: Long,
        lineCallback: ((String) -> Unit)?,
        fsSessionId: String?,
        stopEpoch: Long?,
    ): CommandResult {
        val epoch = stopEpoch ?: stopEpoch(sessionId)
        if (stoppedSince(sessionId, epoch)) return notStarted(sessionId, "before it was queued")
        PRootKernel.boot(appContext)
        val owner = fsSessionId ?: sessionId
        if (owner != sessionId) mountedSessionIds[sessionId] = owner else mountedSessionIds.remove(sessionId)
        PRootKernel.noteLegacySession(appContext, owner)
        // Use the default no-retry predicate. Authorization denial must not
        // cause repeated prompts; no status/output can trigger replay.
        val spawned = java.util.concurrent.atomic.AtomicBoolean(false)
        val outcome = try {
            kotlinx.coroutines.coroutineScope {
                val work = async {
                    GlobalShellThrottle.run(tag = sessionId) {
                        if (stoppedSince(sessionId, epoch)) {
                            CommandResult(output = NOT_STARTED_OUTPUT, exitCode = FreshProcessShell.CANCELLED_EXIT, durationMs = 0L)
                        } else {
                            executeFresh(sessionId, command, timeout, lineCallback, fsSessionId, epoch, spawned)
                        }
                    }
                }
                val watcher = launch {
                    while (isActive && !spawned.get()) {
                        // Re-read spawned: it may have been set since the loop
                        // check, and a spawned command is the group kill's job -
                        // cancelling it here would report "nothing was run"
                        // for a command that already started.
                        if (stoppedSince(sessionId, epoch) && !spawned.get()) {
                            work.cancel(StoppedBeforeStart())
                            break
                        }
                        kotlinx.coroutines.delay(STOP_WATCH_MS)
                    }
                }
                try { work.await() } finally { watcher.cancel() }
            }
        } catch (e: StoppedBeforeStart) {
            return notStarted(sessionId, "while waiting to start")
        } catch (e: kotlinx.coroutines.CancellationException) {
            // Only our own watcher's cancel becomes a result; a cancellation
            // from above (the whole turn was stopped) propagates.
            if (e.cause is StoppedBeforeStart && kotlinx.coroutines.currentCoroutineContext().isActive) {
                return notStarted(sessionId, "while waiting to start")
            }
            throw e
        }
        if (outcome is GlobalShellThrottle.Outcome.Ran && outcome.value.output == NOT_STARTED_OUTPUT) {
            return notStarted(sessionId, "when it was admitted")
        }
        return when (outcome) {
            is GlobalShellThrottle.Outcome.Ran -> {
                if (!outcome.queued) outcome.value
                else outcome.value.copy(
                    queueNote = listOfNotNull(queueNote(outcome.queuedMs, outcome.startRetries), outcome.value.queueNote)
                        .joinToString("\n\n"),
                )
            }
            is GlobalShellThrottle.Outcome.QueueTimedOut -> CommandResult(
                output = "Not run: waited ${outcome.waitedMs / 1000}s for Android's per-app process limit to " +
                    "free up (${outcome.lastLiveCount} Minis processes running, budget " +
                    "${GlobalShellThrottle.PROCESS_BUDGET}), or for the shell to start. Nothing was executed; " +
                    "retry once other commands or background processes have finished.",
                exitCode = 124,
                durationMs = outcome.waitedMs,
            )
        }
    }

    internal fun queueNote(queuedMs: Long, startRetries: Int): String {
        val secs = String.format(java.util.Locale.US, "%.1f", queuedMs / 1000.0)
        val retried = if (startRetries > 0) " Its process failed to start $startRetries time(s) and was retried." else ""
        return "<system-reminder>This command was queued for ${secs}s before it started, because Android " +
            "limits how many processes an app may run at once.$retried It then ran to completion and its output " +
            "is complete, but its measured duration may be inaccurate.</system-reminder>"
    }

    fun sessionDidTerminate(sessionId: String) {
        bumpStopEpoch(sessionId)
        budgetStopEpochs.remove(sessionId)
        mountedSessionIds.remove(sessionId)
        val stoppedFresh = stopFreshShells(sessionId)
        if (stoppedFresh > 0) Log.i(TAG, "[$sessionId] $stoppedFresh command(s) stopped on terminate")
    }

    fun stopCurrentCommand(sessionId: String? = null) {
        if (sessionId != null) {
            bumpStopEpoch(sessionId)
            val fresh = stopFreshShells(sessionId)
            com.openminis.app.logging.AppLogger.info(TAG, "[StopLate] [$sessionId] " +
                (if (stoppedByBudget(sessionId)) "stopped by the time budget" else "stopped by user") +
                ", command killed: freshCommands=$fresh")
        } else {
            ArrayList(freshShells.keys).forEach { stopFreshShells(it) }
            ShellExecutor.destroyCurrent()
        }
    }

    fun interruptForegroundCommands(sessionId: String): Int {
        bumpStopEpoch(sessionId)
        return stopFreshShells(sessionId)
    }

    /**
     * [FIX-261025-05] Bumped by every Stop that reaches [sessionId]'s commands
     * ([stopCurrentCommand] with a session, [interruptForegroundCommands],
     * [sessionDidTerminate]). A command compares it with the value its tool
     * call began with, so a Stop that came while it was still waiting - a
     * `delay` countdown, the process-budget queue, host initialization - keeps it from starting, even though no process existed
     * for the Stop to kill.
     */
    private val stopEpochs = ConcurrentHashMap<String, java.util.concurrent.atomic.AtomicLong>()

    fun stopEpoch(sessionId: String): Long = stopEpochs[sessionId]?.get() ?: 0L

    fun stoppedSince(sessionId: String, epoch: Long): Boolean = stopEpoch(sessionId) != epoch

    private fun bumpStopEpoch(sessionId: String) {
        stopEpochs.computeIfAbsent(sessionId) { java.util.concurrent.atomic.AtomicLong() }.incrementAndGet()
    }

    /** [FIX-261102-12] The epoch a sub agent's time budget stopped it at. */
    private val budgetStopEpochs = ConcurrentHashMap<String, Long>()

    /**
     * [FIX-261102-12] [stopCurrentCommand] for a sub agent out of time. Recorded
     * ahead of the epoch move that wakes a waiting command, so that command
     * reads the right reason. A later Stop moves the epoch and ends this.
     */
    fun stopCommandsForBudget(sessionId: String) {
        budgetStopEpochs[sessionId] = stopEpoch(sessionId) + 1
        stopCurrentCommand(sessionId)
    }

    fun stoppedByBudget(sessionId: String): Boolean = budgetStopEpochs[sessionId] == stopEpoch(sessionId)

    private class StoppedBeforeStart : kotlinx.coroutines.CancellationException("stopped by the user before the command started")

    private fun notStarted(sessionId: String, phase: String): CommandResult {
        com.openminis.app.logging.AppLogger.info(TAG, "[stop-tool] [$sessionId] command stopped $phase - not run")
        val output = if (stoppedByBudget(sessionId)) BUDGET_NOT_STARTED_OUTPUT else NOT_STARTED_OUTPUT
        return CommandResult(output = output, exitCode = FreshProcessShell.CANCELLED_EXIT, durationMs = 0L)
    }

    /** What a command stopped before it started answers. Read by the model. */
    const val NOT_STARTED_OUTPUT = "[Cancelled] Stopped by the user before the command started; nothing was run."

    /** [FIX-261102-12] The same for a stop that came from the time budget, not a person. */
    const val BUDGET_NOT_STARTED_OUTPUT = "[Cancelled] The time budget ran out before the command started; nothing was run."

    private const val STOP_WATCH_MS = 200L

    /**
     * Stop every fresh-process command running for [sessionId].
     *
     * The entries are NOT removed here — each execute() call removes its own
     * in a finally block. Removing them here too would race that cleanup and
     * could drop a set another command had just re-created.
     */
    private fun stopFreshShells(sessionId: String): Int {
        // [T-android-fresh-shells-concurrent] Iterate a snapshot: a command
        // finishing concurrently removes itself from the live set. ArrayList(c)
        // copies via toArray(), which is weakly consistent on a concurrent set;
        // Kotlin's toList() is NOT — for a size-1 collection it calls
        // iterator().next() after reading size, and throws
        // NoSuchElementException if the element was removed in between.
        val snapshot = freshShells[sessionId]?.let { ArrayList(it) } ?: return 0
        snapshot.forEach { runCatching { it.stop() } }
        return snapshot.size
    }

    /** Legacy overload for callers without sessionId. */
    fun stopCurrentCommand() = stopCurrentCommand(sessionId = null)

    suspend fun broadcastTimezoneChange() {
        if (PRootKernel.isBooted) TerminalSession.broadcastTimezone(PRootKernel.updateTimezone())
    }

    suspend fun broadcastProxyChange(cleared: Set<String> = emptySet()) {
        if (!PRootKernel.isBooted) return
        val env = cleared.associateWith { "" } + PRootKernel.updateProxy(appContext) +
            com.openminis.app.network.NetworkShellEnvironment.proxyVariables()
        TerminalSession.broadcastProxy(env)
    }
}
