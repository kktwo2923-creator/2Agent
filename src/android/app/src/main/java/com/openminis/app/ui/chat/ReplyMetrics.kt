package com.openminis.app.ui.chat

import com.openminis.app.usage.StoredUsage
import com.openminis.app.data.model.LLMStreamChunk

/** Use one ordered usage row at a time; never substitute a previous successful request. */
internal object ReplyMetrics {
    fun cachePercent(row: StoredUsage): Double? {
        val total = row.input + row.cacheRead + row.cacheWrite
        if (total <= 0 || row.copied) return null
        // Legacy rows have no cacheReported flag; a positive count is evidence, zero isn't.
        if (row.cacheReported != true && row.cacheRead == 0L && row.cacheWrite == 0L) return null
        return row.cacheRead * 100.0 / total
    }

    fun speed(row: StoredUsage, ms: Long): Double? = if (!row.copied && ms > 0 && row.output > 0)
        row.output * 1000.0 / ms else null

    fun progress(chunk: LLMStreamChunk): Boolean = when (chunk) {
        LLMStreamChunk.Started, is LLMStreamChunk.Finished, is LLMStreamChunk.Usage -> false
        is LLMStreamChunk.Text -> !AssistantTextVisibility.rendersNothing(chunk.text)
        is LLMStreamChunk.ThinkingDelta -> chunk.text.isNotBlank()
        is LLMStreamChunk.ReasoningContent -> false
        else -> true
    }
}
