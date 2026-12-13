package com.openminis.app.sandbox

import java.io.DataInputStream
import java.io.File
import org.junit.Assert.*
import org.junit.Test

class ChrootRuntimeTest {
    @Test fun idValidation() {
        for (bad in listOf("", ".", "..", "x/../y", "a:b", "a'b", "a\nb", "`id`", "a".repeat(129)))
            assertFalse(ChrootRuntime.validId(bad))
        assertTrue(ChrootRuntime.validId("terminal"))
        assertTrue(ChrootRuntime.validId("session_1-123"))
    }

    @Test fun transportIsLengthFramedAndCommitIsLast() {
        val cwd = File("/storage/emulated/0/Documents/2Agent/目录 with space")
        val cmd = "echo '多行'\n: \"${'$'}HOME\"; exit 139"
        val env = linkedMapOf("A" to "'\n=x", "B" to "🐧")
        val input = DataInputStream(ChrootRuntime.frame(cmd, env, cwd).inputStream())
        fun next() = ByteArray(input.readInt()).also { input.readFully(it) }.toString(Charsets.UTF_8)
        assertEquals(cwd.path, next())
        assertEquals(cmd, next())
        for ((k, v) in env) assertEquals("$k=$v", next())
        assertEquals("", next())
        assertEquals('!'.code, input.read())
        assertEquals(-1, input.read())
        for (cmd0 in listOf("x\u0000y", "🐧".repeat(32768)))
            assertTrue(runCatching { ChrootRuntime.frame(cmd0, env, cwd) }.isFailure)
        assertTrue(runCatching { ChrootRuntime.frame(cmd, mapOf("A=B" to "x"), cwd) }.isFailure)
        assertTrue(runCatching { ChrootRuntime.frame(cmd, env, File("relative")) }.isFailure)
    }

    @Test fun bridgeEnvironmentIsClosed() {
        val env = CoreSandbox.environment("a", mapOf("HOME" to "/safe", "MINIS_NATIVE_SOCKET" to "ipc",
            "MINIS_MCP_DIR" to "dir", "API_KEY" to "key", "HTTP_PROXY" to "proxy", "LD_PRELOAD" to "injection"))
        assertEquals(setOf("HOME", "TERM", "NO_COLOR", "PYTHONDONTWRITEBYTECODE", "MINIS_CHAT_SESSION_ID"), env.keys)
        assertEquals("a", env["MINIS_CHAT_SESSION_ID"])
    }

    @Test fun noGuestPgidOrCommandRetry() {
        val dir = File("src/main/java/com/openminis/app/sandbox")
        for (name in listOf("FreshProcessShell", "CoreSandbox", "PersistentShell", "ShellExecutor", "ExecutionCoordinator", "TerminalSession")) {
            val text = File(dir,"$name.kt").readText()
            for (bad in listOf("prootBinary", "ProotRetryFlow", "SeccompFallbackPolicy", "Os.kill(", "forkExec(", "ProcessBuilder(", "executeWarm("))
                assertFalse("$name: $bad", text.contains(bad))
        }
    }
}
