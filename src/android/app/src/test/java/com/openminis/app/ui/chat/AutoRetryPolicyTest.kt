package com.openminis.app.ui.chat

import com.openminis.app.ProductionSources
import com.openminis.app.data.model.LLMError
import com.openminis.app.network.RecoveryContext
import com.openminis.app.provider.openai.StreamDeliveryUnknown
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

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
        val decision = vm.substringAfter("val interruptionClass =").substringBefore("if (autoRetryProvider)")
        assertTrue(decision.contains("retryLadder = if (interruptionClass) INTERRUPTION_RETRY_DELAYS_SEC else AUTO_RETRY_DELAYS_SEC"))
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
}
