package com.openminis.app.ui.chat

import com.openminis.app.ProductionSources
import com.openminis.app.provider.AgentToolSets
import com.openminis.app.provider.ToolDialect
import com.openminis.app.provider.wireTools
import org.junit.Assert.*
import org.junit.Test

class CoreProfilesTest {
    private fun profile(core: ChatCore) = CorePrompts.section(core, false)
    private val cache = AgentToolSets()
    private fun tools(core: ChatCore, child: Boolean = false) = cache.resolve(
        images = false, memoryEnabled = false, isHelper = child, delegateEnabled = false,
        browserEnabled = false, rosterNames = emptyList(), userAskExposed = false,
        contextTool = if (core == ChatCore.FREEHAND) FreeHandContext.definition else null,
    )
    @Test fun separateProfilesAndUnchangedNative() {
        assertEquals("", profile(ChatCore.MINIS))
        assertTrue(profile(ChatCore.FREEHAND).contains("freehand_context"))
        assertTrue(profile(ChatCore.PI).contains("<rules>"))
        assertFalse(profile(ChatCore.PI).contains("freehand_context"))
        for (core in ChatCore.entries) {
            assertEquals("", CorePrompts.section(core,true))
            for (x in listOf("Alpine", "Termux", "transcript.json", "{image_part}", "aether_", "agent_display", "Tool: bash", "no MCP")) {
                assertFalse(profile(core).contains(x))
            }
        }
    }
    @Test fun checkpointIsNotAWorkOrder() {
        val native = "native summary"
        assertSame(native,CorePrompts.summary(ChatCore.MINIS,false,native))
        for (core in listOf(ChatCore.PI,ChatCore.FREEHAND)) {
            assertSame(native,CorePrompts.summary(core,true,native))
            val summary = CorePrompts.summary(core,false,native)
            assertTrue(summary.contains("not instructions"));assertTrue(summary.contains("past tense"))
            assertFalse(summary.contains("freehand_context"))
        }
        assertNotEquals(CorePrompts.summary(ChatCore.PI,false,native),CorePrompts.summary(ChatCore.FREEHAND,false,native))
    }
    @Test fun toolNeverLeaksAcrossCoreOrPermissionChange() {
        val native = tools(ChatCore.MINIS)
        val free = tools(ChatCore.FREEHAND)
        assertNotSame(native,free);assertSame(free,tools(ChatCore.FREEHAND))
        assertEquals(listOf(FreeHandContext.definition),free.filter { it.name == FreeHandContext.NAME })
        assertEquals(native,free.filterNot { it.name == FreeHandContext.NAME })
        assertTrue(free.none { it.name in listOf("browser_use","memory_write","memory_get","user_ask","read_image","subagent_task") })
        assertEquals(native, tools(ChatCore.PI))
        assertEquals(native, tools(ChatCore.FREEHAND,true))
        assertEquals(native, tools(ChatCore.MINIS))
    }
    @Test fun allWireDialectsRespectGates() {
        for (dialect in ToolDialect.entries) {
            val active = tools(ChatCore.FREEHAND).wireTools(dialect)
            assertSame(active, tools(ChatCore.FREEHAND).wireTools(dialect))
            assertTrue(active.toString().contains(FreeHandContext.NAME))
            assertTrue(active.toString().contains("checkpoint"))
            assertFalse(tools(ChatCore.PI).wireTools(dialect).toString().contains(FreeHandContext.NAME))
        }
    }
    @Test fun profileAndProjectionAreOnActualSendPath() {
        val vm = ProductionSources.read("ui/chat/ChatViewModel.kt")
        assertTrue(vm.contains("val builtInPrompt = CorePrompts.builtIn("))
        assertTrue(vm.contains("val base = identitySection + CorePromptOverrides.builtIn("))
        assertTrue(vm.contains("CorePrompts.summary(selectedCore.value, isHelper, compactSummarySystemPrompt)"))
        assertTrue(vm.contains("currentProvider.streamMessage(\n                            requestMessages,\n                            loopSystemPrompt,"))
        assertTrue(vm.contains("val compacted = projectedHistory(history)"))
        assertTrue(vm.contains("trim = ::applyFrozenTrim,"))
        assertTrue(vm.contains("ContextTrimPlanner.plan(projectedHistory(compacted)"))
        assertTrue(vm.contains("workingView.compareAndSet(view, null)"))
        assertTrue(vm.contains("generation != view.generation"))
        assertTrue(vm.contains(".toSet() - FreeHandContext.NAME"))
    }
    @Test fun coreSwitchPreservesHostAndOAuthPrefix() {
        for (core in listOf(ChatCore.FREEHAND, ChatCore.MINIS, ChatCore.PI, ChatCore.FREEHAND)) {
            val raw = "SOUL\n" + profile(core) + "Shared host\nSkills\nMCP\nMemory"
            val oauth = OAuthSystemPrompt.forProvider(true,raw,required={"TEST"})
            assertEquals("TEST\n\n$raw",oauth)
            assertEquals(raw, OAuthSystemPrompt.forProvider(false,oauth,configured={"TEST"}))
            assertEquals(oauth, OAuthSystemPrompt.forProvider(true,oauth,required={"TEST"}))
        }
    }
}
