package com.openminis.app.network

import java.io.IOException
import javax.net.ssl.SSLHandshakeException
import org.junit.Assert.*
import org.junit.Test

class RecoveryContextTest {
    private var now = 100L
    private fun context() = RecoveryContext({}).also { it.clock = { now }; it.begin() }
    private fun attempt(c: RecoveryContext) = RecoveryAttempt(c, { true }, NetworkRuntime.snapshot.generation)

    @Test fun deadlineAndWriteAreMutuallyExclusive() {
        val c = context()
        val a = attempt(c)
        now += 30_000
        assertTrue(a.expire())
        assertThrows(IOException::class.java) { a.permitWrite() }
        assertTrue(c.definitelyUnsent)
        val c2 = context()
        val b = attempt(c2)
        b.permitWrite()
        // Passing the write gate alone is not delivery: request headers have not
        // started yet, so an expired attempt must still be refused.
        assertTrue(c2.definitelyUnsent)
        assertEquals(0, c2.exchanges)
        b.close()
        assertThrows(IOException::class.java) { b.permitWrite() }
        assertEquals(0, c2.exchanges)
    }

    @Test fun neverWriteOnLateTimerOrCancellation() {
        val c = context()
        val a = attempt(c)
        a.close()
        assertThrows(IOException::class.java) { a.permitWrite() }
        val b = attempt(c)
        now += 30_001
        assertThrows(IOException::class.java) { b.permitWrite() }
        assertTrue(IOException("synthetic", SSLHandshakeException("synthetic")).securityFailure())
    }

    @Test fun rateLimitConsumesExistingBudgetAndNeedsExplicitPermit() {
        val c = context()
        assertFalse(c.canRetryAfter(1))
        c.attempt()
        c.rejected429(5)
        assertFalse(c.canRetryAfter(4))
        assertTrue(c.canRetryAfter(5))
        assertFalse(c.canRetryAfter(5))
        now += 5_000
        c.begin()
        assertEquals(25_000L, c.remaining())
        assertEquals(2, c.attempt())
        assertEquals(3, c.attempt())
        c.rejected429(1)
        assertFalse(c.canRetryAfter(1))
        assertNotNull(c.manualReason)
        val slow = context()
        slow.rejected429(2)
        now += 28_000
        assertFalse(slow.canRetryAfter(2))
        val disabled = RecoveryContext({}, retry = false)
        disabled.begin()
        disabled.rejected429(1)
        assertFalse(disabled.canRetryAfter(1))
    }

    @Test fun staleNetworkLossAndDuplicateAttributesDoNotWakeTwice() {
        val network = RecoveryNetwork()
        network.default(1)
        network.default(2)
        val connected = network.state.value
        network.lost(1)
        network.properties(1, "stale", true)
        network.properties(2, "dns-a", true)
        network.properties(2, "dns-a", true)
        assertEquals(connected, network.state.value)
        network.properties(2, "dns-b", true)
        assertEquals(connected.generation + 1, network.state.value.generation)
        network.lost(2)
        assertEquals(false, network.state.value.online)
        repeat(50) {
            assertTrue(RecoveryContext.backoff(1) in 400L..600L)
            assertTrue(RecoveryContext.backoff(2) in 1200L..1800L)
        }
    }

    @Test fun timelineIsOffByDefault() {
        val c = context()
        val logs = mutableListOf<String>()
        c.log = { logs.add(it) }
        c.attempt()
        assertTrue(logs.isEmpty())
    }
}
