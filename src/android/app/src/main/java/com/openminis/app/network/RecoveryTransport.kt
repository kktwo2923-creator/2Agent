package com.openminis.app.network

import com.openminis.app.data.model.LLMError
import com.openminis.app.network.RecoveryContext.Stage
import java.io.IOException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Call
import okhttp3.Callback
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response

internal class RecoveryTransport(
    private val ctx: RecoveryContext,
    private val client: () -> OkHttpClient,
    private val firstMs: Long,
    private val idleMs: Long,
    private val uploadMs: Long,
) {
    /** Enqueue instead of execute: even an uncancellable resolver cannot hold the UI past
     * the deadline. A late callback can only close its own response, never start another call. */
    private suspend fun exchange(
        call: Call,
        attempt: RecoveryAttempt,
        consume: suspend (Response, RecoveryAttempt) -> Unit,
    ) = coroutineScope {
        val ready = CompletableDeferred<Unit>()
        val pending = AtomicReference<Response?>()
        val cancel = launch(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) {
            try { awaitCancellation() } finally {
                attempt.close()
                // Successful consumption must not be reported as a host cancellation.
                if (!attempt.complete) call.cancel()
            }
        }
        val timer = launch(Dispatchers.Default) {
            while (!attempt.complete) {
                val now = ctx.clock()
                val uploaded = attempt.uploadEnd
                val stall = when {
                    !attempt.sent -> if (attempt.expire()) Stage.TIME_LIMIT else null
                    attempt.lastLine != 0L && attempt.firstEvent ->
                        if (now - attempt.lastLine >= idleMs) Stage.IDLE_TIMEOUT else null
                    uploaded == 0L -> if (now - attempt.writeAt >= uploadMs) Stage.UPLOAD_TIMEOUT else null
                    now - uploaded < firstMs -> null
                    attempt.stage == Stage.HEADERS -> Stage.FIRST_TIMEOUT
                    else -> Stage.HEADERS_TIMEOUT
                }
                if (stall != null) {
                    attempt.stall = stall
                    ctx.record(stall)
                    ready.completeExceptionally(IOException("timeout"))
                    call.cancel()
                    break
                }
                delay(if (attempt.sent) 250L else ctx.remaining().coerceIn(1, 100))
            }
        }
        try {
            ensureActive()
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) { ready.completeExceptionally(e) }
                override fun onResponse(call: Call, response: Response) {
                    pending.set(response)
                    if (!ready.complete(Unit)) pending.getAndSet(null)?.close()
                }
            })
            ready.await()
            ensureActive()
            if (!attempt.sent || attempt.stall != null) throw IOException("untracked response")
            ctx.status(null)
            val response = checkNotNull(pending.get())
            consume(response, attempt)
            attempt.complete = true
        } finally {
            attempt.close()
            ready.cancel()
            timer.cancel()
            cancel.cancel()
            runCatching { pending.getAndSet(null)?.close() }
        }
    }

    private suspend fun wait(network: RecoveryNetwork, previous: Long?, backoff: Long) {
        val deadline = ctx.clock() + backoff
        var offline = false
        while (true) {
            currentCoroutineContext().ensureActive()
            if (!ctx.permitted()) throw ctx.failure(RecoveryContext.UNSENT)
            val time = ctx.remaining()
            if (time <= 0) throw ctx.failure(if (ctx.exchanges == 0) RecoveryContext.UNSENT else RecoveryContext.UNKNOWN)
            val state = network.state.value
            ctx.networkGeneration = state.generation
            val pause = if (state.online == false) {
                if (!offline) {
                    ctx.status("网络已断开，等待恢复")
                    ctx.record(Stage.WAIT_NETWORK)
                }
                offline = true
                time
            } else {
                val left = deadline - ctx.clock()
                if (previous == null || previous != state.generation || left <= 0) {
                    if (offline) ctx.status(null)
                    return
                }
                minOf(time, left)
            }
            // One suspended owner; duplicate updates and a simultaneous timeout cannot fan out.
            if (!ctx.permitted()) throw ctx.failure(RecoveryContext.UNSENT)
            withTimeoutOrNull(pause.coerceAtMost(500L)) { network.state.first { it != state } }
        }
    }

    suspend fun run(
        request: Request,
        network: RecoveryNetwork = RecoveryNetwork().open(ctx.appContext),
        consume: suspend (Response, RecoveryAttempt) -> Unit,
    ) {
        var rotation = 0
        try {
            wait(network, null, 0L)
            while (true) {
                val job = currentCoroutineContext()
                job.ensureActive()
                val path = network.state.value
                if (path.online == false) { wait(network, null, 0L); continue }
                val generation = path.generation
                ctx.policyGeneration = NetworkRuntime.snapshot.generation
                val n = ctx.attempt()
                val attempt = RecoveryAttempt(ctx, { job.isActive && network.state.value.let { it.online != false && it.generation == generation } }, ctx.policyGeneration)
                val call = attempt.newCall(client(), request, rotation)
                try {
                    exchange(call, attempt, consume)
                    return
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    job.ensureActive()
                    if (e.securityFailure() || (!attempt.sent && attempt.tls)) {
                        ctx.record(Stage.SECURITY_ERROR)
                        throw ctx.failure(RecoveryContext.SECURITY)
                    }
                    if (attempt.stall != null && attempt.sent) {
                        ctx.record(if (attempt.firstEvent) Stage.PROTOCOL_ERROR else Stage.TIME_LIMIT)
                        throw ctx.failure(if (attempt.firstEvent) RecoveryContext.INTERRUPTED else RecoveryContext.TIMEOUT)
                    }
                    if (attempt.sent || attempt.stage == Stage.HEADERS || ctx.output) {
                        if (e is LLMError && attempt.stage == Stage.HEADERS && !attempt.firstEvent && ctx.manualReason == null) throw e
                        ctx.record(if (attempt.firstEvent) Stage.PROTOCOL_ERROR else Stage.UNKNOWN_DELIVERY)
                        throw ctx.failure(if (attempt.firstEvent) RecoveryContext.INTERRUPTED else RecoveryContext.UNKNOWN)
                    }
                    val dns = attempt.stage == Stage.DNS && e is UnknownHostException
                    val tcp = attempt.tcpFailed && attempt.stage in setOf(Stage.TCP, Stage.PROXY_OR_TUNNEL)
                    if (dns) ctx.record(Stage.DNS_ERROR)
                    if (tcp) ctx.record(Stage.TCP_ERROR)
                    val changed = network.state.value.generation != generation || NetworkRuntime.snapshot.generation != ctx.policyGeneration
                    // A request that failed before requestHeadersStart was never written;
                    // a reused/reset connection at that point is safe to redial.
                    val preWrite = !attempt.sent && e is IOException && attempt.stage == Stage.WRITE_GATE
                    val retryable = preWrite || (changed && e is IOException) || tcp || (dns && (network.state.value.generation != generation ||
                        generateSequence<Throwable>(e) { it.cause }.take(8).any { it is SocketTimeoutException }))
                    if (!ctx.retry || !ctx.permitted() || !retryable || !ctx.available() || attempt.stall != null) {
                        ctx.record(Stage.UNSENT_STOP)
                        throw ctx.failure(if (ctx.exchanges == 0) RecoveryContext.UNSENT else RecoveryContext.UNKNOWN)
                    }
                    if (tcp) rotation++
                    val reason = when { changed -> "网络已变化"; e is SocketTimeoutException -> "连接超时"; else -> "连接失败" }
                    ctx.status("$reason，正在重连（第 ${n + 1}/3 次）")
                    ctx.record(Stage.BACKOFF)
                    wait(network, generation, RecoveryContext.backoff(n))
                }
            }
        } finally {
            network.close()
            ctx.status(null)
        }
    }
}
