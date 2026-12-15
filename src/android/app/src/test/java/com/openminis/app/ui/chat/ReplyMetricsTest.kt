package com.openminis.app.ui.chat

import com.openminis.app.data.model.LLMStreamChunk
import com.openminis.app.data.model.LLMUsage
import com.openminis.app.usage.StoredUsage
import org.junit.Assert.*
import org.junit.Test

class ReplyMetricsTest {
    private fun row(read:Long=0,written:Long=0,seen:Boolean?=null,copied:Boolean=false)=StoredUsage(100,read,written,20,null,seen,copied)
    @Test fun cacheStateIsExplicit() {
        assertEquals(0.0,ReplyMetrics.cachePercent(row(seen=true))!!,0.0)
        assertNull(ReplyMetrics.cachePercent(row(seen=null)))
        assertNull(ReplyMetrics.cachePercent(row(seen=true,copied=true)))
        assertEquals(20.0 / 120.0 * 100.0,ReplyMetrics.cachePercent(row(20,seen=true))!!,0.001)
        assertEquals(0.0,ReplyMetrics.cachePercent(row(0,100,seen=true))!!,0.0)
        assertEquals(20.0,ReplyMetrics.cachePercent(row(40,60,seen=true))!!,0.001)
    }
    @Test fun durationBounds() {
        assertNull(ReplyMetrics.speed(row(),0)); assertEquals(20.0,ReplyMetrics.speed(row(),1000)!!,0.001)
        assertNull(ReplyMetrics.speed(row(copied=true),1000))
    }
    @Test fun onlyActualProgressEndsFirstTokenWait() {
        assertFalse(ReplyMetrics.progress(LLMStreamChunk.Started))
        assertFalse(ReplyMetrics.progress(LLMStreamChunk.Finished(null)))
        assertFalse(ReplyMetrics.progress(LLMStreamChunk.Text("")))
        assertFalse(ReplyMetrics.progress(LLMStreamChunk.Usage(LLMUsage(1, 2, latestContextTokens = 5))))
        assertTrue(ReplyMetrics.progress(LLMStreamChunk.Text("…")))
    }
}
