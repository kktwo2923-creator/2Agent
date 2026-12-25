package com.openminis.app.ui.chat

import com.openminis.app.ProductionSources
import com.openminis.app.data.model.LLMError
import com.openminis.app.network.RecoveryContext
import com.openminis.app.provider.openai.StreamDeliveryUnknown
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class AutoRetryPolicyTest {
    @Test fun taskModeTurnsUseTheSameBoundedRetryLadder() {
        val vm = ProductionSources.read("ui/chat/ChatViewModel.kt")
        val decision = vm.substringAfter("val interruptionClass =").substringBefore("if (autoRetryProvider)")
        assertFalse("task mode must not be excluded from reconnect", decision.contains("!managedGoal"))
        assertFalse("goal continuations must not be excluded from reconnect", decision.contains("!goalContinuation"))
        assertTrue(decision.contains("retryAttempt < retryLadder.size"))
        assertTrue(decision.contains("isAutoRetryableFailure(actual, recovery)"))
        assertTrue("dropped streams use the longer ladder", decision.contains("isInterruptionClassFailure(actual, recovery)"))
        val control = ProductionSources.read("ui/chat/TaskControl.kt")
        val network = control.substringAfter("fun network(").substringBefore("suspend fun report(")
        assertFalse("transient reconnect status must not pause the goal", network.contains("pause("))
        assertTrue("status still surfaces to the task strip", network.contains("status.value = text"))
    }

    @Test fun partialManagedReplyIsAlsoEligibleForBoundedRetry() {
        val vm = ProductionSources.read("ui/chat/ChatViewModel.kt")
        val decision = vm.substringAfter("val interruptionClass =").substringBefore("if (autoRetryProvider)")
        assertFalse(decision.contains("turnTextSb.isEmpty()"))
        assertTrue(decision.contains("retryAttempt < retryLadder.size"))
        assertTrue(decision.contains("isAutoRetryableFailure(actual, recovery)"))
    }

    @Test fun droppedResponsesKeepReconnectingOnTheLongInterruptionLadder() {
        assertTrue(
            "dropped-after-first-event reply is interruption class",
            ChatViewModel.isInterruptionClassFailure(
                LLMError.ProviderError(RecoveryContext.INTERRUPTED),
                RecoveryContext(onStatus = {}).apply { manualReason = RecoveryContext.INTERRUPTED },
            ),
        )
        assertTrue(
            ChatViewModel.isInterruptionClassFailure(
                LLMError.ProviderError(RecoveryContext.UNKNOWN),
                RecoveryContext(onStatus = {}).apply { manualReason = RecoveryContext.UNKNOWN },
            ),
        )
        assertTrue(
            ChatViewModel.isInterruptionClassFailure(
                LLMError.ProviderError(RecoveryContext.TIMEOUT),
                RecoveryContext(onStatus = {}).apply { manualReason = RecoveryContext.TIMEOUT },
            ),
        )
        assertTrue(
            "stream delivery unknown is also an interruption",
            ChatViewModel.isInterruptionClassFailure(StreamDeliveryUnknown()),
        )
        assertFalse(
            "a definite rejection is not an interruption",
            ChatViewModel.isInterruptionClassFailure(LLMError.ProviderError("bad request", 400)),
        )
        assertFalse(
            "security failures stay out of every retry ladder",
            ChatViewModel.isInterruptionClassFailure(
                LLMError.ProviderError(RecoveryContext.SECURITY),
                RecoveryContext(onStatus = {}).apply { manualReason = RecoveryContext.SECURITY },
            ),
        )
        assertTrue(
            "the interruption ladder is much longer than the normal 3-step ladder",
            ChatViewModel.INTERRUPTION_RETRY_DELAYS_SEC.size >= 10 &&
                ChatViewModel.INTERRUPTION_RETRY_DELAYS_SEC.size > ChatViewModel.AUTO_RETRY_DELAYS_SEC.size,
        )
        val last = ChatViewModel.INTERRUPTION_RETRY_DELAYS_SEC.size - 1
        assertTrue(
            "the reconnect backoff is capped rather than doubling without bound",
            ChatViewModel.interruptionRetryDelaySec(last) <= 10,
        )
        assertEquals(1, ChatViewModel.interruptionRetryDelaySec(0))
        assertEquals(10, ChatViewModel.interruptionRetryDelaySec(last))
        val vm = ProductionSources.read("ui/chat/ChatViewModel.kt")
        val decision = vm.substringAfter("val preAnswerTimeout =").substringBefore("if (autoRetryProvider)")
        assertTrue(decision.contains("interruptionClass -> INTERRUPTION_RETRY_DELAYS_SEC"))
        assertTrue(decision.contains("(recoveryOptions.retry || interruptionClass)"))
        val managed = vm.substringAfter("if (autoRetryProvider) {").substringBefore("if (managedInterruption) {")
        assertTrue(managed.contains("interruptionRetryDelaySec(retryAttempt)"))
        assertTrue(managed.contains("_autoRetryMax.value = retryLadder.size"))
    }

    @Test fun retriesOnlyRecoverableProviderAndDeliveryFailure() {
        assertTrue(ChatViewModel.isAutoRetryableFailure(LLMError.ProviderError("连接中断")))
        assertTrue(ChatViewModel.isAutoRetryableFailure(LLMError.ProviderError("HTTP 503", 503)))
        assertTrue(ChatViewModel.isAutoRetryableFailure(StreamDeliveryUnknown()))
        assertFalse(ChatViewModel.isAutoRetryableFailure(LLMError.ProviderError("bad request", 400)))
        assertFalse(ChatViewModel.isAutoRetryableFailure(LLMError.InvalidApiKey()))
        assertFalse(ChatViewModel.isAutoRetryableFailure(LLMError.RateLimited()))
        assertFalse(ChatViewModel.isAutoRetryableFailure(RuntimeException("other")))
    }

    @Test fun securityFailureIsNeverAutoRetried() {
        val security = RecoveryContext(onStatus = {}).apply {
            manualReason = RecoveryContext.SECURITY
        }
        assertFalse(
            ChatViewModel.isAutoRetryableFailure(
                LLMError.ProviderError(RecoveryContext.SECURITY),
                security,
            ),
        )
        assertTrue(
            ChatViewModel.isAutoRetryableFailure(
                LLMError.ProviderError("连接中断"),
                RecoveryContext(onStatus = {}).apply { manualReason = RecoveryContext.UNKNOWN },
            ),
        )
        val vm = ProductionSources.read("ui/chat/ChatViewModel.kt")
        val decision = vm.substringAfter("val interruptionClass =").substringBefore("if (autoRetryProvider)")
        assertTrue(decision.contains("isAutoRetryableFailure(actual, recovery)"))
    }

    @Test fun cleanEofAfterPartialOutputEntersReconnectLadder() {
        assertTrue(ChatViewModel.isDroppedIncompleteReply(null, hasOutput = true))
        assertFalse("an empty stream keeps its empty-turn recovery", ChatViewModel.isDroppedIncompleteReply(null, hasOutput = false))
        assertFalse("a normal finish_reason is never a drop", ChatViewModel.isDroppedIncompleteReply("stop", hasOutput = true))
        val vm = ProductionSources.read("ui/chat/ChatViewModel.kt")
        val guard = vm.substringAfter("val hasPartialOutput =").substringBefore("collectDone = true")
        assertTrue("partial output must be detected", guard.contains("turnTextSb.isNotEmpty() || toolCalls.isNotEmpty()"))
        assertTrue("primary chat turns must throw into the retry handler", guard.contains("interactive && !isHelper"))
        assertTrue(guard.contains("isDroppedIncompleteReply(turnFinishReason, hasPartialOutput)"))
        assertTrue(guard.contains("throw com.openminis.app.provider.openai.StreamDeliveryUnknown()"))
    }

    @Test fun nonOpenAiDroppedSocketsUseTheLongReconnectLadder() {
        val network = LLMError.NetworkError(IOException("connection reset"))
        val transient = LLMError.TransientError("Server returned an empty response")
        assertTrue(ChatViewModel.isInterruptionClassFailure(network))
        assertTrue(ChatViewModel.isInterruptionClassFailure(transient))
        assertTrue(ChatViewModel.isAutoRetryableFailure(network))
        assertTrue(ChatViewModel.isAutoRetryableFailure(transient))
        assertFalse(
            "an HTTP 5xx stays on the fallback path instead of the reconnect ladder",
            ChatViewModel.isInterruptionClassFailure(LLMError.TransientError("overloaded", httpStatus = 503)),
        )
        val vm = ProductionSources.read("ui/chat/ChatViewModel.kt")
        val decision = vm.substringAfter("val interruptionClass =").substringBefore("val retryLadder =")
        assertTrue(
            "interactive interruption-class drops must enter the managed reconnect path",
            decision.contains("(interactive && !isHelper && interruptionClass)"),
        )
    }

    @Test fun preAnswerTimeoutRetriesWithoutWaitingForAnOptIn() {
        val timeout = LLMError.TransientError(
            "No response from the server 600 seconds after the request — it had not started answering",
        )
        assertTrue(ChatViewModel.isPreAnswerTimeout(timeout))
        assertTrue(
            "managed recovery reports the same timeout as a ProviderError",
            ChatViewModel.isPreAnswerTimeout(LLMError.ProviderError(RecoveryContext.TIMEOUT)),
        )
        assertTrue("pre-answer timeout is still interruption-class for goal/final notices", ChatViewModel.isInterruptionClassFailure(timeout))
        assertFalse(ChatViewModel.isPreAnswerTimeout(LLMError.TransientError("stream stalled mid-generation")))
        assertFalse(ChatViewModel.isPreAnswerTimeout(LLMError.ProviderError(RecoveryContext.INTERRUPTED)))
        assertEquals(2, ChatViewModel.PRE_ANSWER_RETRY_DELAYS_SEC.size)
        assertEquals(3, ChatViewModel.preAnswerRetryDelaySec(0))
        assertEquals(10, ChatViewModel.preAnswerRetryDelaySec(1))
        assertEquals(10, ChatViewModel.preAnswerRetryDelaySec(99))
        val vm = ProductionSources.read("ui/chat/ChatViewModel.kt")
        val decision = vm.substringAfter("val preAnswerTimeout =").substringBefore("if (autoRetryProvider)")
        assertTrue(decision.contains("preAnswerTimeout -> PRE_ANSWER_RETRY_DELAYS_SEC"))
        assertTrue(
            "the pre-send experimental switch must not disable reconnect after a timeout",
            decision.contains("(recoveryOptions.retry || interruptionClass)"),
        )
        assertTrue(decision.contains("preAnswerTimeout -> preAnswerRetryDelaySec(retryAttempt)"))
        val waitStart = vm.indexOf("firstTokenWaitJob = viewModelScope.launch {")
        val startedChunk = vm.indexOf("if (chunk is LLMStreamChunk.Started) {")
        assertTrue("wait hint is armed before headers", waitStart in 1 until startedChunk)
        assertFalse(
            "the Started branch must not restart the timer from headers",
            vm.substring(startedChunk, startedChunk + 400).contains("firstTokenWaitJob"),
        )
        assertTrue(vm.contains("val waited = ((android.os.SystemClock.elapsedRealtime() - streamStartMs) / 1000).toInt()"))
    }
}
