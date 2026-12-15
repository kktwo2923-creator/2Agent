package com.openminis.app.network

import java.io.IOException
import java.net.InetAddress
import java.net.Proxy
import java.net.Socket
import java.net.SocketAddress
import java.net.SocketException
import java.util.concurrent.atomic.AtomicInteger
import javax.net.SocketFactory
import javax.net.ssl.SSLHandshakeException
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
import okhttp3.mockwebserver.SocketPolicy
import org.junit.After
import org.junit.Assert.*
import org.junit.Test

class AbortRecoveryTest {
    private val server = MockWebServer().apply { start() }
    private val request = Request.Builder().url(server.url("/chat")).post("fixed-body".toRequestBody()).build()
    private val good = OkHttpClient.Builder().proxy(Proxy.NO_PROXY).build()
    private val c = RecoveryContext({}).apply { begin() }
    private val connects = AtomicInteger()
    private fun broken(make: () -> IOException) = good.newBuilder().socketFactory(object : SocketFactory() {
        override fun createSocket() = object : Socket() {
            override fun connect(endpoint: SocketAddress, timeout: Int) {
                connects.incrementAndGet()
                throw make()
            }
        }
        override fun createSocket(s: String,p: Int) = createSocket()
        override fun createSocket(s: String,p: Int,l: InetAddress,n: Int) = createSocket()
        override fun createSocket(s: InetAddress,p: Int) = createSocket()
        override fun createSocket(s: InetAddress,p: Int,l: InetAddress,n: Int) = createSocket()
    }).build()
    private fun cut() = SocketException("Software caused connection abort")
    @After fun close() = server.shutdown()

    @Test fun tcpAbortRecoversExactlyOnePost() = runBlocking {
        server.enqueue(MockResponse().setBody("done"))
        val transport = RecoveryTransport(c, { if (c.attempts == 1) broken(::cut) else good },3000,3000,3000)
        transport.run(request) { r, _ -> assertEquals("done", r.body!!.string()) }
        assertEquals(2, c.attempts); assertEquals(1, connects.get())
        assertEquals(1, c.exchanges); assertEquals(1, server.requestCount)
        assertEquals("fixed-body", server.takeRequest().body.readUtf8())
    }
    @Test fun repeatedAbortNeverEscapesThreeDialBudget() = runBlocking {
        val t = RecoveryTransport(c, { broken(::cut) },3000,3000,3000)
        assertTrue(runCatching { t.run(request) { _, _ -> error("unexpected") } }.isFailure)
        assertEquals(3, connects.get()); assertEquals(0, server.requestCount); assertTrue(c.definitelyUnsent)
        assertEquals(RecoveryContext.UNSENT, c.manualReason)
    }
    @Test fun noAutomaticReplayAfterRequestRead() = runBlocking {
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST))
        server.enqueue(MockResponse().setBody("unexpected"))
        val t = RecoveryTransport(c, {good},3000,3000,3000)
        assertTrue(runCatching { t.run(request) { _, _ -> error("unexpected") } }.isFailure)
        assertEquals(1, c.attempts); assertEquals(1, server.requestCount); assertFalse(c.definitelyUnsent)
        assertEquals(RecoveryContext.UNKNOWN, c.manualReason)
    }
    @Test fun afterHeadersOrOutputNeverRedials() = runBlocking {
        server.enqueue(MockResponse().setBody("part"))
        val t = RecoveryTransport(c, {good},3000,3000,3000)
        assertTrue(runCatching { t.run(request) { r, a ->
            check(r.body!!.string() == "part"); a.firstEvent = true; c.output=true; throw cut()
        } }.isFailure)
        assertEquals(RecoveryContext.INTERRUPTED,c.manualReason)
        assertEquals(1, c.attempts); assertEquals(1,server.requestCount)
    }
    @Test fun timeoutBeforeAnyResponseIsReportedAsTimeoutNotUnknownDelivery() = runBlocking {
        server.enqueue(MockResponse().setHeadersDelay(5, java.util.concurrent.TimeUnit.SECONDS).setBody("late"))
        val t = RecoveryTransport(c, { good }, 250, 250, 3000)
        assertTrue(runCatching { t.run(request) { _, _ -> error("unexpected") } }.isFailure)
        assertEquals(RecoveryContext.TIMEOUT, c.manualReason)
        assertEquals(1, server.requestCount)
    }
    @Test fun disabledMeansSingleAttempt() = runBlocking {
        val state=RecoveryContext({},retry=false).apply { begin() }
        val t = RecoveryTransport(state, {broken(::cut)},3000,3000,3000)
        assertTrue(runCatching { t.run(request){ _, _ -> error("unexpected") } }.isFailure)
        assertEquals(1, connects.get()); assertEquals(0, server.requestCount)
    }
    @Test fun securityCauseNeverRetries() = runBlocking {
        val t=RecoveryTransport(c,{broken{cut().also{it.initCause(SSLHandshakeException("fixture"))}}},3000,3000,3000)
        assertTrue(runCatching{ t.run(request){_,_->error("unexpected")} }.isFailure)
        assertEquals(1,connects.get());assertEquals(RecoveryContext.SECURITY,c.manualReason)
    }
    @Test fun stopInsideBackoffCannotResurrectRequest() = runBlocking {
        val signal = CompletableDeferred<Unit>()
        val state = RecoveryContext({ if(it?.contains("重连") == true) signal.complete(Unit) }).apply { begin() }
        val t = RecoveryTransport(state,{broken(::cut)},3000,3000,3000)
        val job=launch(Dispatchers.IO) { t.run(request){_,_->error("unexpected")} }
        withTimeout(4000) { signal.await(); job.cancelAndJoin() }
        assertEquals(1,connects.get());assertEquals(0,server.requestCount)
    }
}
