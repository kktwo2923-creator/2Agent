package com.openminis.app.ui.chat

import com.openminis.app.usage.StoredUsageJson
import com.openminis.app.usage.UsageNumbers
import java.util.Locale
import kotlin.math.roundToInt
import org.json.JSONObject

/** Matches the full conversation, not just the LazyColumn's tail. Count a visible user
 * turn once, and only actual tool blocks as steps. Ignore queued drafts and internal nudges. */
internal data class MeterCounts(val rounds: Int, val steps: Int, val inFlight: Map<String,Int>) {
    fun withOverlay(overlay: Map<String, StreamingDelta>): Int {
        var n = steps
        for ((id, delta) in overlay) {
            val count = inFlight[id] ?: continue
            n += delta.toolBlocks.count { it.kind == "tool_use" } - count
        }
        return n.coerceAtLeast(0)
    }
    companion object {
        fun from(messages: List<ChatMessage>): MeterCounts {
            var rounds = 0
            var steps = 0
            val active = mutableMapOf<String, Int>()
            for (m in messages) {
                if (m.isQueued) continue
                if (m.role == "user" && !m.isInternalBridge && m.rendersAsUserBubble()) rounds++
                if (m.role != "assistant") continue
                val n = m.toolBlocks.count { it.kind == "tool_use" }
                steps += n
                active[m.id] = n
            }
            return MeterCounts(rounds, steps, active)
        }
    }
}

/** Rows are ordered, include a blank for an assistant response without usage and
 * contain NO message text. Session totals include copied history. A copied or
 * unreported latest row cannot borrow the previous request's counters. */
internal data class MeterUsage(
    val total: Long = 0,
    val hitPercent: Double? = null,
    val lastHitPercent: Double? = null,
    val lastSpeed: Double? = null,
    val hasTotals: Boolean = false,
) {
    companion object {
        private fun plus(a: Long, b: Long) = a + b.coerceIn(0L, Long.MAX_VALUE - a)
        fun parse(rows: List<String>): MeterUsage {
            var total = 0L
            var hit = 0L
            var denominator = 0L
            var lastRate: Double? = null
            var lastSpeed: Double? = null
            var known = false
            for ((index, raw) in rows.withIndex()) {
                if (raw.isBlank()) continue
                val obj = try { JSONObject(raw) } catch (_: Exception) { continue }
                val u = StoredUsageJson.fromObject(obj)
                val input = u.input + u.cacheRead + u.cacheWrite
                total = plus(total, u.total)
                known = known || u.total > 0 || UsageNumbers.provider(obj,"inputTokens") != null ||
                    UsageNumbers.provider(obj,"outputTokens") != null
                if (u.cacheReported == true || u.cacheRead > 0 || u.cacheWrite > 0) {
                    hit = plus(hit, u.cacheRead)
                    denominator = plus(denominator, input)
                }
                if (index == rows.lastIndex && !u.copied) {
                    lastRate = ReplyMetrics.cachePercent(u)
                    lastSpeed = ReplyMetrics.speed(u, UsageNumbers.stored(obj, "attemptMs", "streamMs"))
                }
            }
            return MeterUsage(total, if (denominator > 0) hit * 100.0 / denominator else null,
                lastRate, lastSpeed, known)
        }
    }
}

internal object MeterText {
    fun speed(rate: Double?): String = rate?.takeIf { it > 0 && it.isFinite() }
        ?.let { String.format(Locale.US, "%.1f", it) } ?: "—"
    fun percent(value: Double?): String = value?.takeIf { it.isFinite() }
        ?.let { "${it.coerceIn(0.0, 100.0).roundToInt()}%" } ?: "—"
    fun tokens(amount: Long): String {
        if (amount < 1_000) return amount.coerceAtLeast(0L).toString()
        var value = amount.toDouble()
        var unit = 0
        while (value >= 999.95 && unit < 6) { value /= 1000.0; unit++ }
        return String.format(Locale.US, "%.1f", value).removeSuffix(".0") + "KMBTPE"[unit-1]
    }
}
