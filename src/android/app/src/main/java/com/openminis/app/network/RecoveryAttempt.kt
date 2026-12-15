package com.openminis.app.network

import com.openminis.app.network.RecoveryContext.Stage
import java.io.IOException
import java.net.ConnectException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NoRouteToHostException
import java.net.Proxy
import java.net.Socket
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.security.GeneralSecurityException
import java.util.concurrent.TimeUnit
import javax.net.SocketFactory
import javax.net.ssl.SSLException
import okhttp3.Call
import okhttp3.Connection
import okhttp3.EventListener
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.Response
import okio.BufferedSink

/** An irrevocable permit. The timer and the last interceptor contend on the same lock. */
internal class RecoveryAttempt(
    private val ctx: RecoveryContext,
    private val ownerActive: () -> Boolean,
    private val policy: Int,
) : EventListener() {
    private var closed = false
    private var createdSocket = false
    @Volatile var sent = false
        private set
    @Volatile var uploadEnd = 0L
        private set
    @Volatile var writeAt = 0L
        private set
    @Volatile var stage = Stage.ATTEMPT
        private set
    @Volatile var socks = false
        private set
    @Volatile var tcpFailed = false
        private set
    @Volatile var proxy = false
        private set
    @Volatile var tls = false
        private set
    @Volatile var firstEvent = false
    @Volatile var lastLine = 0L
    @Volatile var stall: Stage? = null
    @Volatile var complete = false

    private fun valid() = !closed && !sent && ownerActive() && ctx.permitted() && ctx.remaining() > 0 &&
        ctx.manualReason == null && NetworkRuntime.snapshot.generation == policy

    @Synchronized fun expire(): Boolean {
        if (closed || sent || ctx.remaining() > 0) return false
        closed = true
        return true
    }
    @Synchronized fun close() { closed = true }
    @Synchronized fun permitWrite() {
        if (!valid()) throw IOException("write denied")
        writeAt = ctx.clock()
        mark(Stage.WRITE_GATE)
    }
    /** Bytes are not considered sent until OkHttp begins writing the headers. */
    @Synchronized private fun headersStarted() {
        if (closed || sent) return
        sent = true
        ctx.sending()
    }

    @Synchronized private fun reserveSocket() {
        // OkHttp calls createSocket() before each direct/HTTP connect (including new tunnels).
        if (!valid() || createdSocket || ctx.dials >= RecoveryContext.ATTEMPTS) throw IOException("dial denied")
        createdSocket = true
    }
    private fun factory(delegate: SocketFactory): SocketFactory = object : SocketFactory() {
        override fun createSocket(): Socket {
            reserveSocket()
            return delegate.createSocket()
        }
        override fun createSocket(host: String, port: Int): Socket = throw IOException("unexpected dial")
        override fun createSocket(host: String, port: Int, local: InetAddress, localPort: Int): Socket = throw IOException("unexpected dial")
        override fun createSocket(host: InetAddress, port: Int): Socket = throw IOException("unexpected dial")
        override fun createSocket(host: InetAddress, port: Int, local: InetAddress, localPort: Int): Socket = throw IOException("unexpected dial")
    }

    fun newCall(base: OkHttpClient, snapshot: Request, rotate: Int): Call {
        val body = requireNotNull(snapshot.body)
        check(snapshot.method == "POST" && !body.isDuplex())
        val request = snapshot.newBuilder().post(object : RequestBody() {
            override fun isOneShot() = true
            override fun contentLength() = body.contentLength()
            override fun contentType() = body.contentType()
            override fun writeTo(sink: BufferedSink) = body.writeTo(sink)
        }).build()
        val client = NetworkHttp.oneStreamClient(base).newBuilder()
            .retryOnConnectionFailure(false).followRedirects(false).followSslRedirects(false)
            .connectTimeout(ctx.remaining().coerceIn(1, 8000), TimeUnit.MILLISECONDS)
            .eventListener(this)
            .socketFactory(factory(base.socketFactory))
            .dns(object : okhttp3.Dns {
                override fun lookup(hostname: String): List<InetAddress> {
                    val addresses = base.dns.lookup(hostname)
                    if (!ownerActive() || ctx.remaining() <= 0) throw UnknownHostException()
                    val n = if (addresses.isEmpty()) 0 else rotate % addresses.size
                    return addresses.drop(n) + addresses.take(n)
                }
            })
            .addNetworkInterceptor { chain ->
                if (chain.call().isCanceled() || chain.request().url != request.url || chain.request().body !== request.body) {
                    throw IOException("unexpected exchange")
                }
                permitWrite()
                chain.proceed(chain.request())
            }.build()
        return client.newCall(request)
    }

    private fun mark(s: Stage) { stage = s; ctx.record(s) }
    override fun proxySelectStart(call: Call, url: HttpUrl) = mark(Stage.ROUTE)
    override fun dnsStart(call: Call, domainName: String) = mark(Stage.DNS)
    override fun connectStart(call: Call, inetSocketAddress: InetSocketAddress, proxy: Proxy) {
        socks = proxy.type() == Proxy.Type.SOCKS
        this.proxy = proxy.type() != Proxy.Type.DIRECT
        ctx.dial()
        mark(if (this.proxy) Stage.PROXY_OR_TUNNEL else Stage.TCP)
    }
    override fun connectFailed(call: Call, inetSocketAddress: InetSocketAddress, proxy: Proxy, protocol: Protocol?, ioe: IOException) {
        // This callback, unlike callFailed(), is proof of a failed connection leg.
        // Android also throws plain SocketException (ECONNABORTED, ENETRESET).
        // Never infer non-delivery by matching exception text after headers or a write.
        tcpFailed = !sent && !tls && !socks && !ioe.securityFailure() &&
            (ioe is ConnectException || ioe is NoRouteToHostException ||
                (!this.proxy && stage == Stage.TCP && (ioe is SocketTimeoutException || ioe is SocketException)))
    }
    override fun secureConnectStart(call: Call) { tls = true; mark(Stage.TLS) }
    override fun connectionAcquired(call: Call, connection: Connection) = mark(Stage.ACQUIRED)
    override fun requestHeadersStart(call: Call) {
        headersStarted()
        mark(Stage.HEADERS_WRITE)
    }
    override fun requestBodyEnd(call: Call, byteCount: Long) { uploadEnd = ctx.clock(); mark(Stage.UPLOADED) }
    override fun responseHeadersEnd(call: Call, response: Response) { if (response.code >= 200) mark(Stage.HEADERS) }
}

internal fun Throwable.securityFailure() = generateSequence(this) { it.cause }.take(12).any {
    it is SSLException || it is GeneralSecurityException || it is SecurityException
}
