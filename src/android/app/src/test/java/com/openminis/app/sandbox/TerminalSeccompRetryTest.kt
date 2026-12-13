package com.openminis.app.sandbox

import android.content.ContextWrapper
import java.util.concurrent.CompletableFuture
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.*
import org.junit.Test

/** Keep the old name for CI. Even early signal death must NOT cause replay. */
class TerminalSeccompRetryTest {
    private class Fake : TerminalSession.Pty {
        val closed = CompletableFuture<Unit>()
        val status = CompletableFuture<Int>()
        val written = LinkedBlockingQueue<String>()
        override fun read(buf: ByteArray): Int { status.get(); return -5 }
        override fun write(buf: ByteArray, off: Int, len: Int): Int {
            written.put(String(buf, off, len))
            return len
        }
        override fun resize(cols: Int, rows: Int) {}
        override fun waitFor() = status.get()
        override fun close() { status.complete(130); closed.complete(Unit) }
    }

    @Test fun noRetryAfterSignal() {
        val calls = AtomicInteger()
        val fake = Fake()
        val session = TerminalSession(ContextWrapper(null)) { calls.incrementAndGet(); fake }
        session.start()
        fake.status.complete(159)
        fake.closed.get(5, TimeUnit.SECONDS)
        assertEquals(1, calls.get())
        assertEquals(TerminalSession.State.STOPPED, session.state.value)
    }

    @Test fun stopDuringBootClosesLatePty() {
        val gate = CompletableFuture<Unit>()
        val fake = Fake()
        val session = TerminalSession(ContextWrapper(null)) { gate.get(); fake }
        session.start()
        session.stop()
        gate.complete(Unit)
        fake.closed.get(5, TimeUnit.SECONDS)
        assertEquals(TerminalSession.State.STOPPED, session.state.value)
        assertTrue(fake.written.isEmpty())
    }
}
