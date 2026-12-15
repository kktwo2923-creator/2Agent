package com.openminis.app.ui.chat

import com.openminis.app.ProductionSources
import org.junit.Assert.*
import org.junit.Test

class ReplyTailWiringTest {
    private val vm by lazy { ProductionSources.read("ui/chat/ChatViewModel.kt") }
    private val attempt by lazy { vm.substringAfter("while (!collectDone) {").substringBefore("}  // end while (!collectDone)") }
    private fun ordered(source: String, vararg markers: String) {
        var at = 0
        markers.forEach { marker ->
            val next = source.indexOf(marker, at)
            assertTrue("Missing or out of order: $marker", next >= 0)
            at = next + marker.length
        }
    }

    @Test fun collectorFirstAppendArmsEvenWhilePreviousJobIsReturning() {
        assertFalse(attempt.contains("tailJob?.isActive"))
        ordered(attempt, "val replyTail = ReplyTail()", "val firstPending =", "replyTail.append(blockId, chunk.text)",
            "ChatPacing.ready(", "else if (firstPending)", "tailJob = launch", "replyTails[thinkingAssistantId] === replyTail",
            "pendingStreamSnapshot(thinkingAssistantId)", "d.content, true, d.toolBlocks, pacedText = true")
    }

    @Test fun evenTerminalFailureSealsBeforeRetryAndStopCanDrainUntilMainHandoff() {
        val end = attempt.substringAfter("}  // end collect")
        ordered(end, "flushThinking()", "materializeActiveTextBlock(turnSnap)", "detachTail()", "collectDone = true",
            "finally {", "tailJob?.cancel()", "if (collectDone)", "isRealStreamCancellation(e)", "ensureActive()",
            "sealFailure(replyTail)", "flushThinking()", "releaseThinking(discard = true)", "AUTO_RETRY_DELAYS_SEC")
        val seal = vm.substringAfter("suspend fun sealFailure(").substringBefore("\n            }\n")
        ordered(seal, "sealFailedReply(", "withContext(Dispatchers.Main)", "liveTurn.isLive(turnGen)",
            "updateAssistantMessage(", "frame.content, true, frame.toolBlocks", "pacedText = true", "replyTails.remove(thinkingAssistantId, tail)")
        ordered(vm.substringAfter("private fun setInlineError("), "flushAllStreamingDeltas()", "error = safeError")
        ordered(vm.substringAfter("fun retryLast()"), "flushAllStreamingDeltas()", "keptToolBlocks", "poppedAssistant")
        ordered(vm.substringAfter("fun cancelStream(keepBackground"), "liveTurn.cancel()", "streamJob?.cancel()", "flushAllStreamingDeltas()", "handleUserCancelledCleanup()")
        ordered(vm.substringAfter("private fun handleUserCancelledCleanup()"), "InterruptedTurnText.uncommitted(",
            "AgentContentPart.Text(partialText)", "content = partialText", "buildAssistantPartsJson(parts)", "chatRepository.appendMessage(")
    }

    @Test fun eachRetryDiscardsFailedBlocksBeforeNewRequest() {
        ordered(attempt, "discardAttemptBlocks(allToolBlocks, turnStartBlockIndex)", "withContext(Dispatchers.Main)",
            "liveTurn.isLive(turnGen)", "updateAssistantMessage(thinkingAssistantId, accumulatedText, true, allToolBlocks,",
            "isAwaitingModelResponse = true, pacedText = true", "val replyTail = ReplyTail()",
            "currentProvider.streamMessage(", "turnChunks.collect", "throw finalError")
        assertEquals(5, attempt.split("resetFailedAttempt = true").size - 1)
        ordered(attempt, "turnThinking.resetBeforeRetry", "isAwaitingModelResponse = true", "turnTextSb.setLength(0)")
        ordered(attempt, "FallbackNoticeBlocks.put", "uncommittedBlocksFrom = assistantId to turnStartBlockIndex", "turnTextSb.setLength(0)")
    }
}
