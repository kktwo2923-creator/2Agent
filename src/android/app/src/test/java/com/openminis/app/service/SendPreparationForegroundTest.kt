package com.openminis.app.service

import com.openminis.app.ProductionSources
import org.junit.Assert.assertTrue
import org.junit.Test

class SendPreparationForegroundTest {
    private class Driver : FgsStartGate.Driver {
        var accept = true
        var starts = 0
        var stops = 0
        var promoted = false
        override fun dispatchStart(): Boolean { starts++; return accept }
        override fun isLivePromoted() = promoted
        override fun hasLive() = promoted
        override fun refreshLive() = Unit
        override fun stopLiveIfNoStartInFlight(): Boolean {
            if (!promoted) return false
            promoted = false
            stops++
            return true
        }
    }
    private val driver = Driver()
    private val timers = mutableListOf<() -> Unit>()
    private val holds = SendPreparationHolds(driver) { ms, expire ->
        assertTrue(ms in 1L..WakeLockProgressCap.IDLE_GRACE_MS)
        timers.add(expire)
    }

    @Test fun `send then immediate Home needs no second background start`() {
        val first = holds.begin { error("deadline is not Stop") }
        assertTrue(driver.starts == 1)
        driver.accept = false
        driver.promoted = true
        holds.answered()
        val second = holds.begin { error("not stopped") }
        first.close()
        first.close()
        assertTrue(driver.starts == 1 && driver.stops == 0)
        timers.forEach { it() }
        second.close()
        assertTrue(driver.stops == 1 && !holds.active())
    }

    @Test fun `setup cancelled before delivery still answers Android before stopping`() {
        holds.begin {}.close()
        assertTrue(!holds.active() && driver.stops == 0)
        driver.promoted = true
        holds.answered()
        assertTrue(driver.stops == 1)
    }

    @Test fun `refusal leaks no hold and notification Stop ignores handed off work`() {
        driver.accept = false
        holds.begin { error("refused") }
        assertTrue(!holds.active())
        driver.accept = true
        val old = holds.begin { error("already handed off") }
        var stops = 0
        holds.begin { stops++ }
        old.close()
        holds.stopByUser()
        holds.stopByUser()
        assertTrue(stops == 1 && !holds.active())
    }

    @Test fun `foreground preparation precedes load and spans slot admission`() {
        val send = ProductionSources.read("ui/chat/ChatViewModel.kt")
            .substringAfter("private fun sendMessage(").substringBefore("private fun holdSendForContext(")
        val claim = send.indexOf("_isStreaming.value = true")
        val begin = send.indexOf("SessionActivityTracker.beginSendPreparation(")
        val wait = send.indexOf("sessionLoaded.first { it }")
        val slot = send.indexOf("SessionConcurrencyManager.acquireSlot(")
        val active = send.indexOf("SessionActivityTracker.setActive(")
        assertTrue("protect the foreground tap before setup suspends", claim > 0 && begin in claim until wait)
        assertTrue("no fake active session", wait < slot && slot < active)
        assertTrue("release after handoff", send.indexOf("preparation?.close()", active) > active)
        assertTrue("job completion also covers cancellation before body entry", send.contains(".invokeOnCompletion { preparation?.close() }"))
    }
}
