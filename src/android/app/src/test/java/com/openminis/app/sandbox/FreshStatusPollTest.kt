package com.openminis.app.sandbox
import java.io.File
import org.junit.Assert.*
import org.junit.Test
class FreshStatusPollTest {
    @Test fun noStatusPolling() {
        val src = File("src/main/java/com/openminis/app/sandbox/FreshProcessShell.kt").readText()
        assertFalse(src.contains("statusPollMs("))
        assertTrue(src.contains("process.waitFor(2, TimeUnit.SECONDS)"))
    }
}
