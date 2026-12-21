package com.openminis.app.ui.chat

import com.openminis.app.ProductionSources
import com.openminis.app.data.model.LLMError
import com.openminis.app.network.RecoveryContext
import com.openminis.app.provider.openai.StreamDeliveryUnknown
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AutoRetryPolicyTest {
    @Test fun taskModeTurnsUseTheSameBoundedRetryLadder() {
        val vm = ProductionSources.read("ui/chat/ChatViewModel.kt")
        val decision = vm.substringAfter("val autoRetryProvider =").substringBefore("if (autoRetryProvider)")
        assertFalse("task mode must not be excluded from reconnect", decision.contains("!managedGoal"))
        assertFalse("goal continuations must not be excluded from reconnect", decision.contains("!goalContinuation"))
        assertTrue(decision.contains("retryAttempt < AUTO_RETRY_DELAYS_SEC.size"))
        assertTrue(decision.contains("isAutoRetryableFailure(actual, recovery)"))
        val control = ProductionSources.read("ui/chat/TaskControl.kt")
        val network = control.substringAfter("fun network(").substringBefore("suspend fun report(")
        assertFalse("transient reconnect status must not pause the goal", network.contains("pause("))
        assertTrue("status still surfaces to the task strip", network.contains("status.value = text"))
    }

    @Test fun managedRetryRequiresExplicitPreWriteGuard() {
        val vm = ProductionSources.read("ui/chat/ChatViewModel.kt")
        val decision = vm.substringAfter("val autoRetryProvider =").substringBefore("if (autoRetryProvider)")
        assertTrue(decision.contains("safeRedial(recovery, savedTextRow"))
        assertTrue(decision.contains("turnTextSb.isNotEmpty()"))
        val retryBranch = vm.substringAfter("if (autoRetryProvider) {").substringBefore("if (managedInterruption)")
        assertTrue(retryBranch.contains("approveRedial()"))
        assertFalse(retryBranch.contains("taskControl.startCall("))
        assertFalse(retryBranch.contains("freshRecovery()"))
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

    private fun unsent(gate: () -> Boolean = {true}): RecoveryContext =
        RecoveryContext(onStatus = {}, permitted = gate).apply {
            clock = { 20L }; begin(); attempt(); failure(RecoveryContext.UNSENT)
        }

    @Test fun freshPreWriteRetryReusesTheSameBudget() {
        val ctx = unsent()
        assertTrue(ChatViewModel.safeRedial(ctx, null, false, 1000L))
        assertTrue(ctx.approveRedial()); assertFalse(ctx.approveRedial())
        ctx.begin(); ctx.attempt(); ctx.failure(RecoveryContext.UNSENT)
        assertTrue(ctx.approveRedial()); ctx.begin(); ctx.attempt(); ctx.failure(RecoveryContext.UNSENT)
        assertFalse(ctx.approveRedial())
    }
    @Test fun draftOrOutputAlwaysStopsRedial() {
        val ctx = unsent()
        assertFalse(ChatViewModel.safeRedial(ctx, "row", false, 0L))
        assertFalse(ChatViewModel.safeRedial(ctx, null, true, 0L))
        ctx.output = true
        assertFalse(ctx.approveRedial())
    }
    @Test fun noReplayAfterWriteOrUnknownDelivery() {
        val wrote = unsent(); wrote.sending()
        assertFalse(wrote.approveRedial())
        for (reason in listOf(RecoveryContext.SECURITY, RecoveryContext.UNKNOWN, RecoveryContext.TIMEOUT, RecoveryContext.INTERRUPTED)) {
            val c=unsent();c.manualReason=reason
            assertFalse(c.approveRedial())
        }
        assertFalse(ChatViewModel.safeRedial(null,null,false,0L))
    }
    @Test fun withdrawnPermissionOrDeadlineBlocksRetry() {
        var permitted=true
        val ctx=unsent { permitted }
        assertTrue(ctx.canRedialUnsent());permitted=false;assertFalse(ctx.approveRedial())
        permitted=true;ctx.clock = { 29_920L }
        assertFalse(ctx.canRedialUnsent(1000L));ctx.clock={30_021L};assertFalse(ctx.approveRedial())
    }
}
