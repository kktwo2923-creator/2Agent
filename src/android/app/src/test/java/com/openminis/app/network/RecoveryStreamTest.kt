package com.openminis.app.network

import com.openminis.app.data.model.AgentToolDefinition
import com.openminis.app.data.model.LLMStreamChunk
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class RecoveryStreamTest {
    private val chunks = mutableListOf<LLMStreamChunk>()
    private fun run(chat: Boolean, vararg frames: String, suffix: String = ""): Throwable? = runBlocking {
        chunks.clear()
        val c = RecoveryContext({}).apply { begin() }
        val a = RecoveryAttempt(c, { true }, NetworkRuntime.snapshot.generation)
        val raw = frames.joinToString("") { "data: $it\r\n\r\n" } + suffix
        runCatching {
            RecoveryStream(chat, listOf(AgentToolDefinition("safe", "", emptyMap())), c, a, { error("usage") }) {
                chunks.add(it)
            }.read(raw.reader().buffered())
        }.exceptionOrNull()
    }
    private fun notExecutable() {
        assertTrue(chunks.none { it is LLMStreamChunk.ToolCallComplete || it is LLMStreamChunk.ToolUseStart || it is LLMStreamChunk.Finished })
    }
    private val tool = """{"index":0,"id":"c","type":"function","function":{"name":"safe","arguments":"{}"}}"""
    private fun delta(calls: String) = """{"choices":[{"delta":{"tool_calls":[$calls]}}]}"""
    private val finish = """{"choices":[{"delta":{},"finish_reason":"tool_calls"}]}"""
    private val item = """{"type":"function_call","id":"fc_x","call_id":"c","name":"safe","arguments":"{}","status":"completed"}"""
    private val added = """{"type":"response.output_item.added","item":${item.replace("{}", "").replace("completed", "in_progress")}}"""
    private val done = """{"type":"response.output_item.done","item":$item}"""
    private val completed = """{"type":"response.completed","response":{"status":"completed","output":[$item]}}"""

    @Test fun chatRequiresFinishAndDispatchedDone() {
        assertNotNull(run(true, delta(tool)))
        notExecutable()
        assertNotNull(run(true, delta(tool), finish, suffix = "data: [DONE]\n"))
        notExecutable()
        assertNotNull(run(true, delta(tool), "[DONE]"))
        notExecutable()
        for (r in listOf("stop", "length", "content_filter", "bogus")) {
            assertNotNull(run(true, delta(tool), finish.replace("tool_calls", r), "[DONE]"))
            notExecutable()
        }
        assertNull(run(true, delta(tool), finish, "[DONE]"))
        assertEquals(1, chunks.filterIsInstance<LLMStreamChunk.ToolCallComplete>().size)
        assertEquals(LLMStreamChunk.Finished("tool_calls"), chunks.last())
    }
    @Test fun brokenSecondToolBlocksWholeBatch() {
        val second = tool.replace("\"c\"", "\"d\"").replace(":0", ":1")
        for (bad in listOf(second.replace("{}", "{"), second.replace("{}", "{} {}"), second.replace("safe", "other"), tool)) {
            assertNotNull(run(true, delta("$tool,$bad"), finish, "[DONE]"))
            notExecutable()
        }
        assertNull(run(true, delta("$tool,$second"), finish, "[DONE]"))
        assertEquals(2, chunks.filterIsInstance<LLMStreamChunk.ToolCallComplete>().size)
    }
    @Test fun responsesNeedsBothFinalItemAndMatchingBatchButNoSentinel() {
        assertNotNull(run(false, added, done))
        notExecutable()
        assertNotNull(run(false, added, completed))
        notExecutable()
        for (bad in listOf(completed.replace("fc_x", "fc_y"), completed.replace("{}", "[]"), completed.replace("completed", "failed"), "[DONE]")) {
            assertNotNull(run(false, added, done, bad))
            notExecutable()
        }
        assertNull(run(false, added, done, completed, suffix = "data: malformed"))
        assertEquals("c|fc_x", chunks.filterIsInstance<LLMStreamChunk.ToolCallComplete>().single().id)
        assertEquals(LLMStreamChunk.Finished("tool_use"), chunks.last())
    }
    @Test fun strictObjectsOnly() {
        for (bad in listOf("[]", "{} garbage", "{'a':1}", "{a:1}", "{\"a\":01}", "{\"a\":true,}", "{\"a\":1,\"\\u0061\":2}", "{\"x\":1e900}", "{\"x\":/*ok*/1}")) {
            assertTrue(runCatching { RecoveryJson(bad).parse() }.isFailure)
        }
        assertEquals(3, RecoveryJson("""{"a":[true,null,-3.0e+2]}""").parse().getJSONArray("a").length())
    }
    @Test fun noFalseCompletionOnBrokenTextStream() {
        val part = """{"type":"response.output_text.delta","delta":"kept"}"""
        assertNotNull(run(false, part))
        assertEquals(LLMStreamChunk.Text("kept"), chunks.last())
        notExecutable()
    }

    @Test fun reasoningOnlyChatTurnWithStopAndDoneIsComplete() {
        val reasoning = """{"choices":[{"delta":{"reasoning_content":"thinking"}}]}"""
        val finish = """{"choices":[{"delta":{},"finish_reason":"stop"}]}"""
        assertNull(run(true, reasoning, finish, "[DONE]"))
        assertTrue(chunks.any { it == LLMStreamChunk.ThinkingDelta("thinking") })
        assertTrue(chunks.any { it == LLMStreamChunk.ReasoningContent("thinking") })
        assertEquals(LLMStreamChunk.Finished("stop"), chunks.last())
    }

    @Test fun emptyChatTurnWithoutReasoningStillFails() {
        val finish = """{"choices":[{"delta":{},"finish_reason":"stop"}]}"""
        assertNotNull(run(true, finish, "[DONE]"))
        assertTrue(chunks.none { it is LLMStreamChunk.Finished })
    }

    @Test fun emptyReasoningFieldStillFails() {
        val reasoning = """{"choices":[{"delta":{"reasoning_content":""}}]}"""
        val finish = """{"choices":[{"delta":{},"finish_reason":"stop"}]}"""
        assertNotNull(run(true, reasoning, finish, "[DONE]"))
        assertTrue(chunks.none { it is LLMStreamChunk.Finished })
    }
}
