package com.openminis.app.ui.chat

import com.openminis.app.data.ContextSizeMeter
import com.openminis.app.data.model.AgentContentPart.*
import com.openminis.app.data.model.LLMMessage
import com.openminis.app.data.model.LLMMessage.Role
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class FreeHandContextTest {
    private val view = FreeHandContext(71)
    private val body = "internal report abc 中文 \n".repeat(320)
    private val first = LLMMessage(Role.USER, "keep scope and preferences")
    private fun batch(id: String, tool: String = "file_read", content: String = body, error: Boolean = false, image: Boolean = false) = listOf(
        LLMMessage(Role.ASSISTANT, "", contentParts=listOf(ToolUse(id,tool,JSONObject().put("path","input"),thoughtSignature="sig")),reasoningContent="rc"),
        LLMMessage(Role.USER, "", contentParts=listOf(ToolResult(id,tool,content,error,if (image) byteArrayOf(1) else null))),
    )
    private val tail = batch("recent1") + batch("recent2")
    private val history = listOf(first) + batch("item1") + tail
    private fun call(action: String, messages: List<LLMMessage> = history, ids: String="item1", note: String="Validated 3 paths") =
        view.execute(JSONObject().put("action",action).put("ids",ids).put("checkpoint",note), messages, 5120,8192,"test")
    private fun project(ids: String, h: List<LLMMessage>): Boolean {
        call("status",h);return call("compact",h,ids).success
    }
    @Test fun foldsARequestCopyAndRestoresExactly() {
        assertSame(history,view.project(history))
        val status = call("status").output
        assertTrue(status.contains("item1")); assertFalse(status.contains("internal report"))
        assertFalse(status.contains("recent1"));assertTrue(status.contains("5120"))
        assertTrue(call("compact").success)
        val out=view.project(history)
        assertTrue(ContextSizeMeter.estimateTokens(out,true)<ContextSizeMeter.estimateTokens(history,true))
        assertEquals(history.size,out.size)
        history.indices.filterNot {it==2}.forEach { assertSame(history[it],out[it]) }
        val part=out[2].contentParts.single() as ToolResult
        assertEquals("item1",part.id);assertEquals(FreeHandContext.STUB,part.content)
        assertEquals(body,(history[2].contentParts.single() as ToolResult).content)
        assertEquals(out,view.project(history))
        assertTrue(call("restore").success);assertSame(history,view.project(history))
    }
    @Test fun requiresFreshStatusAndAtomicSelection() {
        assertFalse(call("compact").success)
        call("status")
        for (s in listOf("", "item1,unavailable", "item1,item1", "item1,recent2")) assertFalse(call("compact",ids=s).success)
        assertSame(history,view.project(history))
        assertFalse(call("compact",note="").success); assertFalse(call("compact",note="字".repeat(801)).success)
        assertTrue(call("compact").success);assertFalse(call("compact").success)
    }
    @Test fun lateResultOrReusedIdNotHidden() {
        val newer = listOf(first)+batch("item1", content="changed$body")+tail
        call("status");assertFalse(call("compact",newer).success)
        assertTrue(project("item1",history));assertSame(newer,view.project(newer))
    }
    @Test fun protectSensitiveMalformedAndRecentItems() {
        val variants = listOf(batch("item1","user_ask"),batch("item1","memory_get"),batch("item1",image=true),
            batch("item1",error=true),batch("item1",content="tiny"),batch("item1",content="[CONTEXT OFFLOADED] $body"),
            batch("item1",content="<system-reminder>$body"),batch("item1")+batch("item1"),batch("item1").drop(1))
        for (v in variants) assertFalse(project("item1",listOf(first)+v+tail))
        assertFalse(project("recent1",history))
        val carrier=history[2].copy(contentParts=history[2].contentParts+Text("also a summary"))
        assertFalse(project("item1",history.take(2)+carrier+tail))
    }
    @Test fun parallelToolPairAndSessionBoundaries() {
        val a = batch("a");val b = batch("b","shell_execute")
        val joint = listOf(first,a[0].copy(contentParts=a[0].contentParts+b[0].contentParts),
            a[1].copy(contentParts=a[1].contentParts+b[1].contentParts))+tail
        assertTrue(project("b",joint))
        val parts=view.project(joint)[2].contentParts
        assertSame(a[1].contentParts.first(),parts.first())
        assertEquals(FreeHandContext.STUB,(parts.last() as ToolResult).content)
        assertSame(joint,FreeHandContext(72).project(joint))
        view.close();assertSame(joint,view.project(joint));assertFalse(call("status").success)
    }
    @Test fun responsesCompositeIdVisibleAndUnchangedOnWire() {
        val raw = "call_ABC|fc_987"
        val messages = listOf(first) + batch(raw) + tail
        val status = call("status", messages).output
        assertTrue(status.contains("call_ABC file_read")); assertFalse(status.contains("fc_987"))
        assertTrue(call("compact", messages, "call_ABC").success)
        val request = RequestContextBuilder.build(RequestContextBuilder.Input(history = messages, trim = view::project))
        assertTrue(request.diagnostics.orphans.orphanedResults.isEmpty())
        assertTrue(request.diagnostics.orphans.orphanedUses.isEmpty())
        assertEquals(request.outbound, request.messages)
        val result = request.messages[2].contentParts.single() as ToolResult
        assertEquals(raw,result.id); assertEquals(FreeHandContext.STUB,result.content)
        assertSame(messages[1],request.messages[1]); assertEquals(messages,RequestContextBuilder.outbound(RequestContextBuilder.Input(messages)))
    }
    @Test fun mixedCompositeIdsMatchButCollisionsRejected() {
        val mixed = listOf(first, batch("call_ABC|fc_1")[0], batch("call_ABC")[1]) + tail
        assertFalse(project("call_ABC", mixed + batch("call_ABC|fc_2")))
        assertTrue(project("call_ABC", mixed))
        assertEquals(FreeHandContext.STUB,(view.project(mixed)[2].contentParts.single() as ToolResult).content)
    }
    @Test fun boundedAndNoUnpairedOperations() {
        val messages=listOf(first)+(1..28).flatMap {batch("b$it")}+tail
        assertEquals(24,call("status",messages).output.lines().drop(1).size)
        assertFalse(call("compact",messages,(1..13).joinToString(","){"b$it"}).success)
        assertFalse(call("unknown").success)
    }
}
