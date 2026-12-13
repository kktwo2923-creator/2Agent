package com.openminis.app.sandbox

import android.content.Context
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import android.os.ParcelFileDescriptor
import kotlinx.coroutines.channels.Channel
import java.lang.ref.WeakReference
import java.util.concurrent.CopyOnWriteArrayList

/** Android interactive shell. The native helper opens devpts only after dropping
 * credentials; the app receives a real master via SCM_RIGHTS. There is no
 * interactive su stream, prompt injection, host pid signalling or auto-restart. */
class TerminalSession internal constructor(
    private val context: Context,
    private val testPty: (() -> Pty)?,
) {
    constructor(context: Context) : this(context, null)

    internal interface Pty : AutoCloseable {
        fun read(buf: ByteArray): Int
        fun write(buf: ByteArray, off: Int, len: Int): Int
        fun resize(cols: Int, rows: Int)
        fun waitFor(): Int
    }

    private class NativePty(private val process: GuestProcess) : Pty {
        // Pin the descriptor for each in-flight call; a concurrent stop must
        // never redirect an old read/write into a newly opened session.
        @Synchronized private fun dup() = ParcelFileDescriptor.dup(checkNotNull(process.master).fileDescriptor)
        override fun read(buf: ByteArray) = dup().use { PtyBridge.readBytes(it.fd, buf, 0, buf.size) }
        override fun write(buf: ByteArray, off: Int, len: Int) = dup().use { PtyBridge.writeBytes(it.fd, buf, off, len) }
        override fun resize(cols: Int, rows: Int) {
            dup().use { check(PtyBridge.setWindowSize(it.fd, cols, rows) >= 0) }
        }
        override fun waitFor() = process.waitFor()
        @Synchronized override fun close() { process.destroy() }
    }

    companion object {
        internal fun terminalEnvironment(system: Map<String, String>, user: Map<String, String>): Map<String, String> =
            LinkedHashMap(system).apply { putAll(user) }

        private const val TAG = "TerminalSession"
        private const val READ_BUFFER_SIZE = 8192
        private const val CHUNK_SIZE = 2048
        const val DEFAULT_COLS = 80
        const val DEFAULT_ROWS = 24
        internal fun exitNotice(status: Int) = "\r\n[Process exited: exit code $status]\r\n"

        /** [FIX-261113-08] Shown once when input arrives and no shell can take it. Pure. */
        internal fun inputDroppedNotice(state: State): String = when (state) {
            State.BOOTING ->
                "\r\n\u001b[2m[2Agent] The shell is still starting. Input is ignored until the prompt appears.\u001b[0m\r\n"
            else ->
                "\r\n\u001b[2m[2Agent] The shell is not running, so input is ignored. " +
                    "Close the terminal and open it again.\u001b[0m\r\n"
        }

        /**
         * Weak-reference registry of live sessions so the Application can push
         * environment updates (e.g. ACTION_TIMEZONE_CHANGED) into already-running
         * interactive shells. Stale weak refs are cleaned on each iteration.
         */
        private val liveSessions = CopyOnWriteArrayList<WeakReference<TerminalSession>>()

        /** Broadcast `export TZ=<value>` to every live interactive shell. */
        fun broadcastTimezone(tz: String) {
            val dead = mutableListOf<WeakReference<TerminalSession>>()
            for (ref in liveSessions) {
                val s = ref.get()
                if (s == null) { dead.add(ref); continue }
                if (s.isRunning) s.applyTimezone(tz)
            }
            liveSessions.removeAll(dead)
        }

        /**
         * Broadcast the HTTP-proxy env block to every live interactive shell.
         * Sends `export KEY=value` for each pair — empty values clear a
         * previously-set proxy in one round trip.
         */
        fun broadcastProxy(env: Map<String, String>) {
            val dead = mutableListOf<WeakReference<TerminalSession>>()
            for (ref in liveSessions) {
                val s = ref.get()
                if (s == null) { dead.add(ref); continue }
                if (s.isRunning) s.applyEnvMap(env)
            }
            liveSessions.removeAll(dead)
        }
    }

    enum class State { IDLE, BOOTING, RUNNING, STOPPED }

    private val _state = MutableStateFlow(State.IDLE)
    val state: StateFlow<State> = _state.asStateFlow()

    /** Raw PTY output bytes (not sanitized — feed directly into TerminalEmulator). */
    private val _outputBytes = MutableSharedFlow<ByteArray>(
        extraBufferCapacity = 64,
        onBufferOverflow = kotlinx.coroutines.channels.BufferOverflow.DROP_OLDEST,
    )
    val outputBytes: SharedFlow<ByteArray> = _outputBytes.asSharedFlow()

    /** Counter bumped on every reset() / clearOutput() — lets UI wipe emulator state. */
    private val _clearVersion = MutableStateFlow(0)
    val clearVersion: StateFlow<Int> = _clearVersion.asStateFlow()

    private class Session(val pty: Pty) {
        val input = Channel<ByteArray>(capacity = 512)
        fun close() { input.cancel(); pty.close() }
    }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lifecycleLock = Any()
    @Volatile private var current: Session? = null
    @Volatile private var generation = 0L
    @Volatile private var droppedNoticeFor: State? = null
    @Volatile private var cols = DEFAULT_COLS
    @Volatile private var rows = DEFAULT_ROWS
    val isRunning: Boolean get() = _state.value == State.RUNNING

    private suspend fun open(sessionId: String?, stopped: () -> Boolean): Pty {
        testPty?.let { return it() }
        val app = context.applicationContext
        PRootKernel.boot(app)
        val id = sessionId ?: "terminal"
        require(ChrootRuntime.validId(id))
        val owner = ExecutionCoordinator.mountedSessionIdFor(id)
        val cwd = ChrootRuntime.workspace(app, owner)
        val env = ChrootRuntime.environment(app, owner, id, ExecutionCoordinator.envVarRepository?.allAsDict().orEmpty())
        env["TERM"] = "xterm-256color"
        env.remove("NO_COLOR")
        val payload = ChrootRuntime.frame("", env, cwd)
        val guest = ChrootRuntime.prepare(app, owner, cwd, tty = true, stopped = stopped)
        try {
            if (guest.storageLimited) _outputBytes.emit("[2Agent] 目录保护已降级为外部存储只读，请核对挂载目录。\r\n".toByteArray())
            val pty = NativePty(guest)
            pty.resize(cols, rows)
            check(!stopped())
            guest.submit(payload)
            return pty
        } catch (t: Throwable) {
            guest.destroy()
            throw t
        }
    }

    fun start(sessionId: String? = null, initialCols: Int = DEFAULT_COLS, initialRows: Int = DEFAULT_ROWS) {
        val token = synchronized(lifecycleLock) {
            if (_state.value == State.RUNNING || _state.value == State.BOOTING) return
            _state.value = State.BOOTING
            droppedNoticeFor = null
            cols = initialCols.coerceIn(1, 65535)
            rows = initialRows.coerceIn(1, 65535)
            ++generation
        }
        scope.launch {
            var started: Session? = null
            try {
                val session = Session(open(sessionId) { token != generation })
                started = session
                synchronized(lifecycleLock) {
                    if (token != generation) return@launch
                    session.pty.resize(cols, rows)
                    current = session
                    liveSessions.add(WeakReference(this@TerminalSession))
                    _state.value = State.RUNNING
                }
                val label = if (sessionId == null) "Global terminal" else "Chat ${sessionId.take(8)}"
                _outputBytes.emit("\u001b[2m[2Agent] $label · Android /system/bin/sh · app UID, not root\u001b[0m\r\n".toByteArray())
                val reader = scope.launch { readLoop(session) }
                scope.launch { writeLoop(session) }
                val status = session.pty.waitFor()
                kotlinx.coroutines.withTimeoutOrNull(500L) { reader.join() }
                if (token == generation) _outputBytes.emit(exitNotice(status).toByteArray())
            } catch (e: Throwable) {
                if (token == generation) {
                    Log.e(TAG, "Terminal failed (${e.javaClass.simpleName})")
                    val msg = launchIssue(e)
                    _outputBytes.emit("\r\n[$msg]\r\n".toByteArray())
                }
            } finally {
                synchronized(lifecycleLock) {
                    if (token == generation) clearLocked()
                }
                started?.close()
            }
        }
    }

    private suspend fun readLoop(session: Session) {
        val buf = ByteArray(READ_BUFFER_SIZE)
        try {
            while (current === session) {
                val n = session.pty.read(buf)
                if (n <= 0 || current !== session) break
                _outputBytes.emit(buf.copyOf(n))
            }
        } catch (_: Exception) {
            if (current === session) session.close()
        }
    }

    private suspend fun writeLoop(session: Session) {
        try {
            for (bytes in session.input) {
                var off = 0
                while (off < bytes.size && current === session) {
                    val n = session.pty.write(bytes, off, minOf(CHUNK_SIZE, bytes.size - off))
                    check(n > 0)
                    off += n
                }
            }
        } catch (_: Exception) {
            if (current === session) session.close()
        }
    }

    fun sendRawBytes(bytes: ByteArray) {
        if (bytes.isEmpty()) return
        val session = current
        if (session == null) {
            val now = _state.value
            if (droppedNoticeFor != now) {
                droppedNoticeFor = now
                _outputBytes.tryEmit(inputDroppedNotice(now).toByteArray())
            }
            return
        }
        if (session.input.trySend(bytes.copyOf()).isFailure) {
            _outputBytes.tryEmit("\r\n[Terminal input busy; input ignored.]\r\n".toByteArray())
        }
    }

    /**
     * Send a UTF-8 string to the PTY, mirroring iOS TerminalInputView.insertText
     * semantics while covering the cases that iOS handles implicitly through UIKit:
     *
     *  - Unicode (CJK, emoji, combining chars): UTF-8 encoded verbatim.
     *  - Line endings: `\r\n` and bare `\n` both collapse to `\r`. A TTY expects
     *    CR for Enter; the kernel's ICRNL termios flag translates CR → NL on the
     *    shell's read side, so the shell sees a newline as usual.
     *  - Large pastes: chunked into ≤2048-byte writes and yielded between chunks
     *    so the PTY's input buffer has time to drain and bytes aren't dropped.
     *
     * Ctrl sequences, arrow keys, and function keys come through TerminalInputView
     * (hardware keys / accessory bar) as already-translated byte arrays via
     * [sendRawBytes]. They deliberately do NOT go through [sendText] — that
     * mirrors the iOS split where insertText handles printable text and
     * pressesBegan handles function/arrow keys.
     */
    fun sendText(text: String) {
        if (text.isEmpty()) return
        val normalized = normalizeLineEndings(text)
        sendRawBytes(normalized.toByteArray(Charsets.UTF_8))
    }

    /** Collapse CRLF / LF to CR so a real TTY treats them as Enter. */
    private fun normalizeLineEndings(text: String): String {
        // Fast path: no newlines to rewrite.
        if ('\n' !in text && '\r' !in text) return text
        val sb = StringBuilder(text.length)
        var i = 0
        val n = text.length
        while (i < n) {
            val c = text[i]
            when (c) {
                '\r' -> {
                    sb.append('\r')
                    // Swallow a following \n so \r\n becomes a single \r.
                    if (i + 1 < n && text[i + 1] == '\n') i++
                }
                '\n' -> sb.append('\r')
                else -> sb.append(c)
            }
            i++
        }
        return sb.toString()
    }

    /** Legacy API — same as [sendText] but appends a newline. Kept for the deprecated line-input UI. */
    @Deprecated("Use sendText / sendRawBytes instead — real TTY doesn't line-buffer.")
    fun sendInput(text: String) {
        // Use CR, not LF — a real TTY treats CR as Enter (termios ICRNL handles the rest).
        sendRawBytes((normalizeLineEndings(text) + "\r").toByteArray(Charsets.UTF_8))
    }

    /** Send SIGINT (Ctrl+C handled by kernel thanks to termios ISIG). */
    fun sendInterrupt() {
        // With a real PTY, writing 0x03 to the master triggers SIGINT via
        // termios VINTR — which is the correct, portable path.
        sendRawBytes(byteArrayOf(0x03))
    }

    /** Resize PTY window — emits SIGWINCH so the shell redraws its prompt. */
    fun setWindowSize(newCols: Int, newRows: Int) {
        if (newCols <= 0 || newRows <= 0) return
        cols = newCols
        rows = newRows
        val session = current ?: return
        runCatching { session.pty.resize(cols, rows) }
    }

    private fun clearLocked() {
        current = null
        liveSessions.removeAll { it.get() === this || it.get() == null }
        _state.value = State.STOPPED
    }

    fun stop() {
        val session = synchronized(lifecycleLock) {
            generation++
            current.also { clearLocked() }
        }
        session?.close()
    }

    /**
     * Push a new TZ value into the running interactive shell via stdin.
     * Uses CR as the line terminator (termios ICRNL maps it to NL for the shell).
     */
    private fun applyTimezone(tz: String) {
        if (current == null) return
        val line = "export TZ='${tz.replace("'", "'\\''")}'\r"
        sendRawBytes(line.toByteArray(Charsets.UTF_8))
    }

    /**
     * Push a block of env vars into the running interactive shell via stdin.
     * Each key is `export`ed on its own line with POSIX single-quote escaping.
     * Empty values are exported verbatim — this lets a proxy-unset transition
     * clear previously-set proxy vars in one round trip.
     */
    private fun applyEnvMap(env: Map<String, String>) {
        if (current == null || env.isEmpty()) return
        val sb = StringBuilder()
        for ((k, v) in env) {
            val escaped = v.replace("'", "'\\''")
            sb.append("export ").append(k).append("='").append(escaped).append("'\r")
        }
        sendRawBytes(sb.toString().toByteArray(Charsets.UTF_8))
    }

    /** Signal UI to wipe the emulator. No PTY bytes are written. */
    fun clearOutput() {
        _clearVersion.value = _clearVersion.value + 1
    }

}
