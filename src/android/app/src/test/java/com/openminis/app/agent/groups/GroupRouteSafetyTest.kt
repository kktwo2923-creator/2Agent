package com.openminis.app.agent.groups

import com.openminis.app.data.model.LLMModel
import com.openminis.app.data.model.ModelEntry
import com.openminis.app.data.model.ModelOverrides
import java.nio.file.Files
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class GroupRouteSafetyTest {
    private fun entry(provider: String, input: String? = null, output: String? = null) = ModelEntry(
        providerInstanceId = provider, uuid = "entry-$provider",
        baseModel = LLMModel("same-model-id", "Model", "custom",
            inputModalities = input?.let { listOf(it) }, outputModalities = output?.let { listOf(it) }),
    )

    @Test fun missingOverrideCannotEscapeToAnyOtherProvider() {
        val attempts = mutableListOf<String>()
        val result = GroupTextRoute.choose("deleted", "pinned", "default", { id ->
            attempts += id
            if (id == "deleted") emptyList() else listOf(entry(id))
        }) { error("must never fall through") }
        assertNull(result)
        assertEquals(listOf("deleted"), attempts)
    }

    @Test fun explicitPinAndDefaultWithoutUsableMemberFailClosed() {
        for (pin in listOf(null, "pinned")) {
            val result = GroupTextRoute.choose(null, pin, "default", { id ->
                assertEquals(pin ?: "default", id)
                listOf(entry("image", output = "image"),entry("hidden").copy(isHidden = true))
            }) { error("unexpected provider fallback") }
            assertNull(result)
        }
    }

    @Test fun validRoomWinsAndMixedGroupSkipsIncompatibleEntries() {
        val right = entry("chosen", "TEXT_INPUT", "text_output")
        val result = GroupTextRoute.choose("room", "agent", "default", { id ->
            assertEquals("room", id)
            listOf(entry("image", output = "image"), entry("audio", input = "audio"), right, entry("other"))
        }) { error("unexpected unbound") }
        assertSame(right, result)
    }

    @Test fun automaticRoutingOnlyWithoutAnyBinding() {
        val auto = entry("auto")
        assertSame(auto, GroupTextRoute.choose(null, null, null, { error("unbound") }) {
            listOf(entry("audio", output = "audio"),auto)
        })
        assertNull(GroupTextRoute.choose(" ", null, null, { error("blank pin") }) { error("fallthrough") })
    }

    @Test fun effectiveModalitiesAreChecked() {
        val text = entry("base")
        assertTrue(GroupTextRoute.eligible(text))
        assertFalse(GroupTextRoute.eligible(text.copy(overrides = ModelOverrides(outputModalities = listOf("image")))))
        assertFalse(GroupTextRoute.eligible(text.copy(overrides = ModelOverrides(inputModalities = listOf("audio_input")))))
        assertFalse(GroupTextRoute.accepts(text.baseModel.copy(voiceRole = "tts")))
        assertTrue(GroupTextRoute.accepts(text.baseModel.copy(outputModalities = listOf("image", "text"))))
    }

    private val names = mapOf("a" to "Amy", "b" to "Bob", "c" to "Cal")
    private fun scenario(test: suspend (AgentGroupFileStore, AgentGroup) -> Unit) {
        val dir = Files.createTempDirectory("group-route").toFile()
        try {
            val store = AgentGroupFileStore(dir)
            val group = AgentGroupRules.create("Audit", routing = GroupRoutingMode.PANEL, leadId = "a",
                members = listOf(GroupMember("a"), GroupMember("b",modelGroupId="bound"), GroupMember("c")))
            store.save(group)
            runBlocking { test(store, group) }
        } finally { dir.deleteRecursively() }
    }

    @Test fun removedBeforeCallDoesNotReachRunner() = scenario { store, g ->
        var calls = 0
        val runner = GroupMemberRunner { _,_,_,_,_,_,_ -> calls++; GroupMemberReply("ok") }
        val result = AgentGroupOrchestrator(store, runner).sendUserMessage(g.id, "go", names) {
            if (it is GroupTurnEvent.SpeakerStarted) store.save(g.copy(members = g.members.drop(1),leadId = "b"))
        }
        assertEquals(0, calls)
        assertNotNull(result?.stoppedReason)
    }

    @Test fun removedNextMemberStopsQueueButKeepsAccruedUsage() = scenario { store, g ->
        val calls = mutableListOf<String>()
        val runner = GroupMemberRunner { _,id,_,_,_,_,_ ->
            calls += id
            store.updateExisting(g.id) { it.copy(members = it.members.filterNot { m -> m.agentId == "b" }) }
            GroupMemberReply("ok", tokens = 13)
        }
        val result = AgentGroupOrchestrator(store, runner).sendUserMessage(g.id, "go", names)!!
        assertEquals(listOf("a"), calls)
        assertNotNull(result.stoppedReason)
        assertEquals(13L, result.group.spentTotalTokens)
        assertEquals(listOf("a","c"), store.group(g.id)!!.members.map { it.agentId })
    }

    @Test fun changingOverrideDuringRoundCannotUseNewDestination() = scenario { store, g ->
        val runner = GroupMemberRunner { _,id,_,_,_,_,_ ->
            assertEquals("a",id)
            store.save(g.copy(members=g.members.map { if (it.agentId=="b") it.copy(modelGroupId=null) else it }))
            GroupMemberReply("ok")
        }
        val result = AgentGroupOrchestrator(store, runner).sendUserMessage(g.id, "go", names)!!
        assertNotNull(result.stoppedReason)
        assertEquals(1, result.messages.count { it.role==GroupMessage.ROLE_AGENT })
    }

    @Test fun deletedRoomIsNotRecreatedByLateUsage() = scenario { store, g ->
        val runner = GroupMemberRunner { _,_,_,_,_,_,_ -> store.delete(g.id); GroupMemberReply("late",tokens=11) }
        assertNull(AgentGroupOrchestrator(store, runner).sendUserMessage(g.id, "go", names))
        assertNull(store.group(g.id))
        assertTrue(store.messages(g.id).isEmpty())
    }
}
