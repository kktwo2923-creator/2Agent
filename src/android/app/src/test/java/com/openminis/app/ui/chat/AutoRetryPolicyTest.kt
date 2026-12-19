package com.openminis.app.ui.chat

import com.openminis.app.ProductionSources
import com.openminis.app.data.model.LLMError
import com.openminis.app.network.RecoveryContext
import com.openminis.app.provider.openai.StreamDeliveryUnknown
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AutoRetryPolicyTest {
    @Test fun partialManagedReplyIsAlsoEligibleForBoundedRetry() {
        val vm = ProductionSources.read("ui/chat/ChatViewModel.kt")
        val decision = vm.substringAfter("val autoRetryProvider =").substringBefore("if (autoRetryProvider)")
        assertFalse(decision.contains("turnTextSb.isEmpty()"))
        assertTrue(decision.contains("retryAttempt < AUTO_RETRY_DELAYS_SEC.size"))
        assertTrue(decision.contains("isAutoRetryableFailure(actual, recovery)"))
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
        val decision = vm.substringAfter("val autoRetryProvider =").substringBefore("if (autoRetryProvider)")
        assertTrue(decision.contains("isAutoRetryableFailure(actual, recovery)"))
    }
}
