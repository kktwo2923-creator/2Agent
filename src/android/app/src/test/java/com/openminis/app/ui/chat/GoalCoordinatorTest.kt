package com.openminis.app.ui.chat

import com.openminis.app.data.db.ChatDao
import com.openminis.app.data.repository.ChatRepository
import com.openminis.app.provider.AgentToolSets
import com.openminis.app.provider.ToolDialect
import com.openminis.app.provider.wireTools
import java.lang.reflect.Proxy
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class GoalCoordinatorTest {
    private val repo = ChatRepository(Proxy.newProxyInstance(ChatDao::class.java.classLoader,arrayOf(ChatDao::class.java)) { _,_,_ -> error("draft must not touch storage") } as ChatDao)
    private var live = 1L
    private val control = TaskControl(repo,{"__new__draft"},{ it==live })
    private suspend fun report(n:Int) = control.report(live,JSONObject().put("action","progress")
        .put("progress","第${n}份文件已校验").put("evidence","report-$n.txt 共 ${n*7} 行"),"检查结果")
    private suspend fun start() {
        assertTrue(control.configure(GoalMode.create("整理文档","检查每个文件",2)))
        control.begin(live,true,false)
    }
    @Test fun extraRequestsRequireNewEvidenceAndBudget() = runBlocking {
        start()
        repeat(2) { n ->
            control.startCall(live)
            assertTrue(report(n+1).success)
            assertTrue(control.shouldWrap(live))
            assertEquals(n+1,control.reserve(live,true)?.used)
            assertFalse(control.shouldWrap(live))
        }
        assertTrue(report(3).success)
        assertNull(control.reserve(live,true))
        assertEquals("paused",control.goal.value?.status)
        assertEquals(2,control.goal.value?.used)
    }
    @Test fun staleCallbacksCannotReviveStoppedTask() = runBlocking {
        start(); report(1);control.stop();live++
        control.network(1L,"late")
        assertNull(control.status.value); assertNull(control.reserve(1L,true))
        assertFalse(report(2).success);assertTrue(control.holdQueue)
        control.begin(live,false,false)
        assertFalse(control.goalTool()); assertFalse(control.active(live))
    }
    @Test fun transientNetworkDropRecoversInsteadOfPausing() = runBlocking {
        start();report(1);control.network(live,"等待网络")
        // A recoverable reconnect status leaves the goal active; clearing the
        // status lets the turn hand off to the next auto-continuation.
        assertEquals("active",control.goal.value?.status)
        control.network(live,null)
        assertEquals(1,control.reserve(live,true)?.used)
        assertEquals("active",control.goal.value?.status)
    }
    @Test fun unrecoveredNetworkAtTurnEndPausesInsteadOfSpendingExtra() = runBlocking {
        start();report(1);control.network(live,"等待网络")
        assertNull(control.reserve(live,true));assertEquals(0,control.goal.value?.used)
        assertEquals("paused",control.goal.value?.status)
    }
    @Test fun userQueueWinsOverResume() = runBlocking {
        start();report(1);assertNull(control.reserve(live,false));assertEquals(0,control.goal.value?.used)
        assertFalse(report(2).success)
    }
    @Test fun toolsArePrivateToEnabledMainChat() {
        val registry=AgentToolSets()
        for (core in ChatCore.entries) for (helper in listOf(false,true)) for (enabled in listOf(false,true)) {
            val tools = registry.resolve(false,false,helper,false,false,emptyList(),false,
                if (core==ChatCore.FREEHAND) FreeHandContext.definition else null,if(enabled) GoalMode.tool else null)
            assertEquals(enabled && !helper, tools.any {it.name==GoalMode.NAME})
            assertEquals(core==ChatCore.FREEHAND && !helper, tools.any {it.name==FreeHandContext.NAME})
            for(dialect in ToolDialect.entries) assertEquals(enabled && !helper,tools.wireTools(dialect).toString().contains(GoalMode.NAME))
        }
    }
    @Test fun incompleteBatchFreezesEvenWithNewCallIdentity() {
        val old = InterruptedCall("round",2,"tools",tools=mapOf("tool1" to "done", "tool2" to "running"))
        assertTrue(InterruptedCall.decode(old.json()).unknownTool)
        assertTrue(old.copy(phase="results",tools=mapOf("changed" to "unknown")).unknownTool)
        assertFalse(old.copy(phase="results",tools=mapOf("tool1" to "done")).unknownTool)
    }
}
