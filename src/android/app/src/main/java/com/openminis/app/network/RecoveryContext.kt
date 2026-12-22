package com.openminis.app.network

import android.content.Context
import com.openminis.app.data.model.LLMError
import com.openminis.app.logging.AppLogger
import java.util.UUID
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.random.Random

/** One owner per logical VM call. Never carry this into the next tool round. */
internal class RecoveryContext(
    val onStatus: (String?) -> Unit,
    val observe: Boolean = false,
    val retry: Boolean = true,
    val appContext: Context? = null,
    val permitted: () -> Boolean = { true },
) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<RecoveryContext> {
        const val WINDOW = 30_000L
        const val ATTEMPTS = 3
        const val UNKNOWN = "连接中断，未收到完整回复；请求可能已送达，已停止自动重发。请确认后手动重试。"
        const val INTERRUPTED = "回复中断，请求可能已送达，已停止自动重发。请确认后手动继续。"
        const val TIMEOUT = "等待服务端响应超时，尚未收到回复；已停止自动重发，请稍后手动重试。"
        const val UNSENT = "连接未恢复，请检查网络后手动重试。"
        const val SECURITY = "安全连接失败，请检查证书和网络设置。"
        fun backoff(attempt: Int): Long = if (attempt == 1) Random.nextLong(400, 601) else Random.nextLong(1200, 1801)
    }

    @Volatile var handled = false
    @Volatile var manualReason: String? = null
    @Volatile var definitelyUnsent = false
    @Volatile internal var attempts = 0
        private set
    @Volatile internal var dials = 0
        private set
    @Volatile internal var exchanges = 0
        private set
    @Volatile internal var networkGeneration = 0L
    @Volatile internal var policyGeneration = 0
    @Volatile internal var output = false
    @Volatile internal var clock: () -> Long = {
        runCatching { android.os.SystemClock.elapsedRealtime() }.getOrDefault(0L)
            .takeIf { it > 0 } ?: (System.nanoTime() / 1_000_000L)
    }
    private var started: Long? = null
    private var retryAt: Long? = null
    private var approved = false
    private val logicalId = UUID.randomUUID()
    internal var log: (String) -> Unit = { AppLogger.info("Recovery", it) }

    @Synchronized fun remaining(): Long = WINDOW - (started?.let { clock() - it } ?: 0L)

    // Reuse one clock and one dial budget across the VM and the transport.
    // An explicit failure before the first write is the only re-collectable drop.
    @Synchronized fun canRedialUnsent(waitMs: Long = 0): Boolean =
        handled && retry && !approved && definitelyUnsent && exchanges == 0 && !output &&
            manualReason == UNSENT && retryAt == null && attempts in 1 until ATTEMPTS &&
            dials < ATTEMPTS && waitMs >= 0 && remaining() > waitMs && permitted()

    @Synchronized fun approveRedial(): Boolean {
        if (!canRedialUnsent()) return false
        manualReason = null
        retryAt = clock()
        approved = true
        return true
    }

    /** An explicit 429 approval also uses the same budget.
     * Reserve it once, consume on entry and re-check time again before dial/write. */
    @Synchronized fun canRetryAfter(waitSeconds: Int): Boolean {
        val earliest = retryAt ?: return false
        val wait = waitSeconds * 1000L
        if (approved || !retry || wait < 0 || manualReason != null || output) return false
        if (attempts >= ATTEMPTS || dials >= ATTEMPTS || remaining() <= wait) {
            manualReason = "已达到连接恢复上限，请稍后手动重试。"
            return false
        }
        val resumeAt = clock() + wait
        if (resumeAt < earliest) return false
        retryAt = resumeAt
        approved = true
        return true
    }

    @Synchronized fun begin() {
        if (handled && (!approved || clock() < (retryAt ?: Long.MAX_VALUE) || remaining() <= 0 || manualReason != null)) {
            throw failure(manualReason ?: UNKNOWN)
        }
        handled = true
        if (started == null) started = clock()
        retryAt = null
        approved = false
        definitelyUnsent = exchanges == 0
        record(Stage.BEGIN)
    }

    @Synchronized fun rejected429(seconds: Int?) {
        retryAt = clock() + (seconds ?: 0).coerceAtLeast(0) * 1000L
    }

    @Synchronized fun available() = remaining() > 0 && attempts < ATTEMPTS && dials < ATTEMPTS && manualReason == null
    @Synchronized fun attempt(): Int {
        if (!available()) throw failure(if (exchanges == 0) UNSENT else UNKNOWN)
        attempts++
        record(Stage.ATTEMPT)
        return attempts
    }
    @Synchronized fun dial() { dials++ }
    @Synchronized fun sending() {
        definitelyUnsent = false
        exchanges++
        record(Stage.WRITE_GATE)
    }
    @Synchronized fun failure(reason: String): LLMError.ProviderError {
        manualReason = manualReason ?: reason
        return LLMError.ProviderError(manualReason!!)
    }

    enum class Stage {
        BEGIN, WAIT_NETWORK, BACKOFF, ATTEMPT, ROUTE, DNS, TCP, PROXY_OR_TUNNEL, TLS, ACQUIRED,
        WRITE_GATE, HEADERS_WRITE, UPLOADED, HEADERS, EVENT, OUTPUT, TEXT, COMPLETE, CANCELLED,
        TIME_LIMIT, UPLOAD_TIMEOUT, HEADERS_TIMEOUT, FIRST_TIMEOUT, IDLE_TIMEOUT, SECURITY_ERROR,
        DNS_ERROR, TCP_ERROR, HTTP_REJECTED, UNKNOWN_DELIVERY, PROTOCOL_ERROR, UNSENT_STOP,
    }
    // No untrusted string, URL, argument, request header or exception can enter this formatter.
    fun record(stage: Stage) {
        if (!observe) return
        runCatching {
            log("id=$logicalId attempt=$attempts dial=$dials exchange=$exchanges ms=${WINDOW - remaining()} " +
                "network=$networkGeneration policy=$policyGeneration output=$output stage=$stage")
        }
    }
    fun status(value: String?) { runCatching { onStatus(value) } }
}
