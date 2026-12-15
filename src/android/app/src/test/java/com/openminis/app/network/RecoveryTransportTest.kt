package com.openminis.app.network

import java.net.InetAddress
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import org.junit.After
import org.junit.Assert.*
import org.junit.Test

class RecoveryTransportTest {
    private val server = MockWebServer().apply { start() }
    private val client = OkHttpClient.Builder().proxy(java.net.Proxy.NO_PROXY).build()
    private val request = Request.Builder().url(server.url("/synthetic-marker")).post("synthetic-marker".toRequestBody()).build()
    private val c = RecoveryContext({}, observe = true)
    private val logs = java.util.concurrent.CopyOnWriteArrayList<String>()
    init { c.log = { logs.add(it) }; c.begin() }
    @After fun close() = server.shutdown()
    private fun transport(base: OkHttpClient = client) = RecoveryTransport(c, { base }, 3000, 3000, 3000)

    @Test fun noRedirectOr503FollowUp() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(503).setHeader("Retry-After", "0"))
        server.enqueue(MockResponse().setBody("unexpected"))
        transport().run(request) { r, _ -> assertEquals(503, r.code) }
        assertEquals(1, server.requestCount)
        assertEquals(1, c.exchanges)
        assertTrue(logs.any { "stage=HEADERS_WRITE" in it })
        assertTrue(logs.none { "synthetic-marker" in it || "localhost" in it || "127.0.0.1" in it })
    }
    @Test fun redirectNotFollowed() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(307).setHeader("Location", server.url("/elsewhere")))
        server.enqueue(MockResponse().setBody("unexpected"))
        transport().run(request) { r, _ -> assertEquals(307, r.code) }
        assertEquals(1, server.requestCount)
    }
    @Test fun disconnectAfterReadNeverReplays() = runBlocking {
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST))
        server.enqueue(MockResponse().setBody("unexpected"))
        val result = runCatching { transport().run(request) { _, _ -> error("unexpected") } }
        assertTrue(result.isFailure)
        assertEquals(1, server.requestCount)
        assertEquals(1, c.attempts)
        assertFalse(c.definitelyUnsent)
        assertEquals(RecoveryContext.UNKNOWN, c.manualReason)
    }
    // Use a synthetic socket, not a public black hole, to model a stalled connect.
    private fun failingClient() = client.newBuilder().socketFactory(object : javax.net.SocketFactory() {
        override fun createSocket() = object : java.net.Socket() {
            override fun connect(endpoint: java.net.SocketAddress, timeout: Int) {
                if (timeout !in 1..8000) throw java.io.IOException("unexpected timeout")
                throw SocketTimeoutException("synthetic-marker")
            }
        }
        override fun createSocket(h: String, p: Int) = createSocket()
        override fun createSocket(h: String, p: Int, local: InetAddress, port: Int) = createSocket()
        override fun createSocket(h: InetAddress, p: Int) = createSocket()
        override fun createSocket(h: InetAddress, p: Int, local: InetAddress, port: Int) = createSocket()
    }).build()

    @Test fun transientTcpTimeoutThenOnePost() = runBlocking {
        server.enqueue(MockResponse().setBody("ok"))
        val t = RecoveryTransport(c, { if (c.attempts == 1) failingClient() else client }, 3000, 3000, 3000)
        t.run(request) { r, _ -> assertEquals("ok", r.body!!.string()) }
        assertEquals(2, c.attempts)
        assertEquals(2, c.dials)
        assertEquals(1, c.exchanges)
        assertEquals(1, server.requestCount)
    }
    @Test fun tcpBudgetExhaustsAtThreeIncludingFirst() = runBlocking {
        assertTrue(runCatching { transport(failingClient()).run(request) { _, _ -> error("unexpected") } }.isFailure)
        assertEquals(3, c.attempts)
        assertEquals(3, c.dials)
        assertEquals(0, server.requestCount)
        assertTrue(c.definitelyUnsent)
        assertEquals(RecoveryContext.UNSENT, c.manualReason)
    }
    @Test fun temporaryDnsFailureCanRetrySameSnapshot() = runBlocking {
        server.enqueue(MockResponse().setBody("ok"))
        var count = 0
        val dns = object : Dns {
            override fun lookup(hostname: String): List<InetAddress> {
                if (++count == 1) throw UnknownHostException("synthetic-marker").apply { initCause(SocketTimeoutException()) }
                return listOf(InetAddress.getByName("127.0.0.1"))
            }
        }
        val fake = request.newBuilder().url(request.url.newBuilder().host("synthetic.invalid").build()).build()
        transport(client.newBuilder().dns(dns).build()).run(fake) { r, _ -> assertEquals("ok", r.body!!.string()) }
        assertEquals(2, c.attempts)
        assertEquals(1, server.requestCount)
        assertEquals("synthetic-marker", server.takeRequest().body.readUtf8())
        assertTrue(logs.none { "synthetic" in it })
    }
    @Test fun cancellationDuringOfflineNeverDials() = runBlocking {
        val network = RecoveryNetwork().apply { default(null) }
        val waiting = CompletableDeferred<Unit>()
        val ctx = RecoveryContext({ if (it != null) waiting.complete(Unit) }).apply { begin() }
        val job = launch(Dispatchers.IO) {
            RecoveryTransport(ctx, { client }, 5000, 5000, 5000).run(request, network) { _, _ -> error("unexpected") }
        }
        withTimeout(2000) { waiting.await(); job.cancelAndJoin() }
        network.default(1)
        assertEquals(0, ctx.attempts)
        assertEquals(0, server.requestCount)
    }
    @Test fun cancelBlockedRead() = runBlocking {
        server.enqueue(MockResponse().setBody("late").setBodyDelay(3, TimeUnit.SECONDS))
        val started = CompletableDeferred<Unit>()
        val job = launch(Dispatchers.IO) {
            transport().run(request) { response, _ -> started.complete(Unit); response.body!!.string() }
        }
        withTimeout(2000) { started.await(); job.cancelAndJoin() }
        assertEquals(1, server.requestCount)
    }
}
