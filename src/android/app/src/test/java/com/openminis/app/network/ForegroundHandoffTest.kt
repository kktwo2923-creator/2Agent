package com.openminis.app.network

import com.openminis.app.ProductionSources
import java.net.InetAddress
import java.net.Proxy
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.*
import org.junit.Test

class ForegroundHandoffTest {
    @Test fun staleEventsAndLinkChangesCannotUnblockRestrictedUid() {
        val n = RecoveryNetwork()
        n.default(1); n.blocked(1,true)
        val version = n.state.value.generation
        n.blocked(1,true); n.default(1)
        assertEquals(version, n.state.value.generation)
        n.properties(1,"old",true); n.properties(1,"new",true)
        n.blocked(2,false); assertEquals(false,n.state.value.online)
        n.default(2); n.blocked(1,true); n.lost(1)
        assertEquals(true,n.state.value.online)
        n.lost(2); n.blocked(2,false)
        assertEquals(false,n.state.value.online)
    }

    @Test fun blockedThenAllowedOrStopped() = runBlocking {
        for (stop in listOf(false,true)) MockWebServer().use { server ->
            server.start(InetAddress.getByName("127.0.0.1"),0)
            server.enqueue(MockResponse().setBody("done"))
            val n=RecoveryNetwork().apply { default(9); blocked(9,true) }
            val waiting=CompletableDeferred<Unit>()
            val c=RecoveryContext({ if(it!=null)waiting.complete(Unit) }).apply { begin() }
            val request=Request.Builder().url("http://127.0.0.1:${server.port}/chat").post("synthetic".toRequestBody()).build()
            val t=RecoveryTransport(c,{ OkHttpClient.Builder().proxy(Proxy.NO_PROXY).build() },5000,5000,5000)
            val job=launch(Dispatchers.IO) { t.run(request,n) { r,_->assertEquals("done",r.body!!.string()) } }
            withTimeout(5000) {
                waiting.await();assertEquals(0,c.dials)
                if(stop) job.cancelAndJoin()
                n.blocked(9,false); n.blocked(9,false); job.join()
            }
            assertEquals(if(stop) 0 else 1,server.requestCount)
            if(!stop) assertEquals("synthetic",server.takeRequest(1,TimeUnit.SECONDS)!!.body.readUtf8())
        }
    }

    @Test fun sourceGuardsNonInteractivePathsAndStaleNumbers() {
        val vm=ProductionSources.read("ui/chat/ChatViewModel.kt")
        val prefs=ProductionSources.read("ui/chat/TaskControl.kt")
        val view=ProductionSources.read("ui/chat/ChatScreen.kt")
        assertTrue(prefs.contains("getBoolean(\"retry\",true)"))
        assertTrue(vm.contains("interactive && !isHelper && pendingScriptedTurn == null"))
        assertTrue(vm.contains("val flowRecovery = recovery"))
        assertTrue(vm.contains("requestFlow.flowOn(Dispatchers.IO + flowRecovery)"))
        assertTrue(vm.contains("queued.all { it.origin == QueuedPromptOrigin.USER && it.prefill.isEmpty() }"))
        assertTrue(vm.contains("lastUsage = null\n                    turnChunks.collect"))
        assertTrue(ProductionSources.read("data/db/ChatDao.kt").contains("COALESCE(token_usage, '')"))
        val start=view.indexOf("// ─── Input area")
        val meter=view.indexOf("ComposerTokenBar(viewModel",start)
        assertTrue(start>=0 && meter>view.indexOf("SwipeToSendHint(",start) && meter<view.indexOf("ComposerMoveUi(",start))
        assertTrue(view.substring(meter,meter+140).contains("showTokenUsageSheet = true"))
    }
}
