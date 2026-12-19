package com.openminis.app.agent.groups

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class AgentGroupFileStoreTest {
    private fun tempDir(): File = Files.createTempDirectory("agent-groups-test").toFile()

    private fun sampleGroup(id: String = "g1", updatedAt: Long = 100L) = AgentGroup(
        id = id,
        name = "研发群 $id",
        goal = "完成功能",
        memo = "用中文回答",
        routing = GroupRoutingMode.ROUND_ROBIN,
        leadId = "a",
        members = listOf(GroupMember("a", "主持"), GroupMember("b", "实现")),
        handoffLimit = 3,
        budget = GroupBudget(totalUsd = 5.0, totalTokens = 20_000),
        spentTotalTokens = 123,
        updatedAt = updatedAt,
    )

    @Test fun savesLoadsSortsAndDeletesGroups() {
        val dir = tempDir()
        try {
            val store = AgentGroupFileStore(dir)
            assertTrue(store.groups().isEmpty())
            assertNull(store.group("missing"))

            val first = sampleGroup("a1", updatedAt = 100L)
            val second = sampleGroup("b2", updatedAt = 200L)
            store.save(first)
            store.save(second)
            assertEquals(listOf("b2", "a1"), store.groups().map { it.id })
            assertEquals(first, store.group("a1"))
            assertEquals(second, store.group("b2"))

            // Overwrite keeps a single file and updates fields.
            val updated = second.copy(name = "改名了", updatedAt = 300L)
            store.save(updated)
            assertEquals(updated, store.group("b2"))
            assertEquals(2, dir.listFiles()!!.count { it.name.startsWith("group-") && it.name.endsWith(".json") })

            store.delete("a1")
            assertNull(store.group("a1"))
            assertEquals(listOf("b2"), store.groups().map { it.id })
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun appendsReplacesAndCapsMessages() {
        val dir = tempDir()
        try {
            val store = AgentGroupFileStore(dir)
            val group = sampleGroup()
            store.save(group)
            assertTrue(store.messages(group.id).isEmpty())

            val first = GroupMessage(round = 1, role = GroupMessage.ROLE_USER, text = "你好")
            val second = GroupMessage(
                round = 1, role = GroupMessage.ROLE_AGENT, speakerId = "a", speakerName = "主持",
                text = "你好，我是主持", tokens = 30, modelLabel = "m1",
            )
            store.appendMessage(group.id, first)
            store.appendMessage(group.id, second)
            assertEquals(listOf(first, second), store.messages(group.id))

            val replaced = listOf(second.copy(text = "替换后"))
            store.replaceMessages(group.id, replaced)
            assertEquals(replaced, store.messages(group.id))

            val many = (1..(AgentGroupFileStore.MAX_MESSAGES + 5)).map {
                GroupMessage(round = it, role = GroupMessage.ROLE_USER, text = "m$it")
            }
            store.replaceMessages(group.id, many)
            val kept = store.messages(group.id)
            assertEquals(AgentGroupFileStore.MAX_MESSAGES, kept.size)
            assertEquals("m6", kept.first().text)
            assertEquals("m${many.size}", kept.last().text)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun ndjsonLogAppendsIncrementallySurvivesReopenAndRecoversPartialTail() {
        val dir = tempDir()
        try {
            val store = AgentGroupFileStore(dir)
            val group = sampleGroup("log")
            store.save(group)
            val first = GroupMessage(round = 1, role = GroupMessage.ROLE_USER, text = "第一行\n带换行")
            val second = GroupMessage(round = 1, role = GroupMessage.ROLE_AGENT, speakerId = "a", speakerName = "主持", text = "第二行")
            store.appendMessage(group.id, first)
            store.appendMessage(group.id, second)

            // Disk format: one JSON object per line (no array wrapper).
            val lines = File(dir, "messages-log.json").readLines().filter { it.isNotBlank() }
            assertEquals(2, lines.size)
            assertTrue(lines[0].startsWith("{"))

            // Simulate a process restart: a fresh store reads the same two messages.
            assertEquals(listOf(first, second), AgentGroupFileStore(dir).messages(group.id))

            // A kill mid-append can leave a partial final line without newline.
            val file = File(dir, "messages-log.json")
            file.appendText("{\"id\":\"cut")
            val restart = AgentGroupFileStore(dir)
            assertEquals(listOf(first, second), restart.messages(group.id))

            // The next append must start on a new line and stay readable after another reopen.
            val third = GroupMessage(round = 2, role = GroupMessage.ROLE_USER, text = "第三行")
            restart.appendMessage(group.id, third)
            val reopened = AgentGroupFileStore(dir).messages(group.id)
            assertEquals(listOf(first, second, third), reopened)
            assertTrue(reopened.none { it.role == GroupMessage.ROLE_SYSTEM })
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun legacyArrayTranscriptIsMigratedToAppendOnlyLines() {
        val dir = tempDir()
        try {
            val group = sampleGroup("legacy")
            val legacy = listOf(
                GroupMessage(round = 1, role = GroupMessage.ROLE_USER, text = "旧消息一"),
                GroupMessage(round = 1, role = GroupMessage.ROLE_AGENT, speakerId = "a", speakerName = "主持", text = "旧消息二"),
            )
            dir.mkdirs()
            File(dir, "messages-legacy.json").writeText(AgentGroupCodec.encodeMessages(legacy))
            val store = AgentGroupFileStore(dir)
            assertEquals(legacy, store.messages(group.id))

            // Migration rewrote the file as NDJSON so appending does not rewrite everything.
            val lines = File(dir, "messages-legacy.json").readLines().filter { it.isNotBlank() }
            assertEquals(2, lines.size)
            assertTrue(lines.all { it.startsWith("{") })

            val appended = GroupMessage(round = 2, role = GroupMessage.ROLE_USER, text = "新消息")
            store.appendMessage(group.id, appended)
            assertEquals(legacy + appended, AgentGroupFileStore(dir).messages(group.id))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun messagesCacheIsInvalidatedOnDeleteAndReplace() {
        val dir = tempDir()
        try {
            val store = AgentGroupFileStore(dir)
            val group = sampleGroup("cache")
            store.save(group)
            val one = GroupMessage(round = 1, role = GroupMessage.ROLE_USER, text = "1")
            store.appendMessage(group.id, one)
            assertEquals(listOf(one), store.messages(group.id))
            val two = GroupMessage(round = 1, role = GroupMessage.ROLE_USER, text = "2")
            store.replaceMessages(group.id, listOf(two))
            assertEquals(listOf(two), store.messages(group.id))
            store.delete(group.id)
            assertTrue(store.messages(group.id).isEmpty())
            assertTrue(File(dir, "messages-cache.json").exists().not())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun appendCompactsOnlyAtTheWatermark() {
        val dir = tempDir()
        try {
            val store = AgentGroupFileStore(dir)
            val group = sampleGroup("trim")
            store.save(group)
            val file = File(dir, "messages-trim.json")
            val total = AgentGroupFileStore.MAX_MESSAGES + AgentGroupFileStore.TRIM_HEADROOM + 5
            repeat(total) { i ->
                store.appendMessage(group.id, GroupMessage(round = 1, role = GroupMessage.ROLE_USER, text = "m$i"))
            }
            val kept = store.messages(group.id)
            assertEquals(AgentGroupFileStore.MAX_MESSAGES, kept.size)
            assertEquals("m${total - 1}", kept.last().text)
            assertEquals("m${total - AgentGroupFileStore.MAX_MESSAGES}", kept.first().text)
            // Compaction rewrote the log back down to the cap instead of growing forever.
            val lines = file.readLines().count { it.isNotBlank() }
            assertTrue(lines <= AgentGroupFileStore.MAX_MESSAGES + AgentGroupFileStore.TRIM_HEADROOM + 1)
            assertEquals(kept, AgentGroupFileStore(dir).messages(group.id))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun lastMessageReadsOnlyTheTailAndSurvivesAColdStart() {
        val dir = tempDir()
        try {
            val store = AgentGroupFileStore(dir)
            val group = sampleGroup("tail")
            store.save(group)
            assertNull(store.lastMessage(group.id))

            val first = GroupMessage(round = 1, role = GroupMessage.ROLE_USER, text = "开头")
            val last = GroupMessage(round = 2, role = GroupMessage.ROLE_AGENT, speakerId = "a", speakerName = "主持", text = "最新一条")
            store.appendMessage(group.id, first)
            store.appendMessage(group.id, last)
            // Warm cache and cold read agree.
            assertEquals(last, store.lastMessage(group.id))
            assertEquals(last, AgentGroupFileStore(dir).lastMessage(group.id))

            // A log far larger than the tail window still yields the newest message even
            // though the read starts in the middle of an earlier line.
            val big = (1..400).map { GroupMessage(round = it, role = GroupMessage.ROLE_USER, text = "长".repeat(600) + it) }
            store.replaceMessages(group.id, big)
            val cold = AgentGroupFileStore(dir)
            assertEquals(big.last(), cold.lastMessage(group.id))
            assertTrue(File(dir, "messages-tail.json").length() > 64 * 1024)

            // A truncated final line is skipped, not surfaced as a broken message.
            File(dir, "messages-tail.json").appendText("{\"id\":\"cut")
            assertEquals(big.last(), AgentGroupFileStore(dir).lastMessage(group.id))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun lastMessageSurvivesALastLineLargerThanTheTailWindow() {
        val dir = tempDir()
        try {
            val store = AgentGroupFileStore(dir)
            val group = sampleGroup("giant")
            store.save(group)
            // Every control char becomes a 6-byte \uXXXX JSON escape, pushing one
            // full-length message's line well past the 64 KiB tail window.
            val huge = GroupMessage(
                round = 1, role = GroupMessage.ROLE_AGENT, speakerId = "a", speakerName = "主持",
                text = "\u0001".repeat(AgentGroupLimits.MESSAGE_MAX),
            )
            val first = GroupMessage(round = 1, role = GroupMessage.ROLE_USER, text = "开头")
            store.appendMessage(group.id, first)
            store.appendMessage(group.id, huge)
            val file = File(dir, "messages-giant.json")
            val lastLine = file.readLines().last { it.isNotBlank() }
            assertTrue(lastLine.toByteArray(Charsets.UTF_8).size > 64 * 1024)

            // Cold store (no message cache) must still surface the newest message.
            assertEquals(huge, AgentGroupFileStore(dir).lastMessage(group.id))
            assertEquals(huge, store.lastMessage(group.id))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun lastMessageFallsBackToTheLegacyArrayPath() {
        val dir = tempDir()
        try {
            dir.mkdirs()
            val legacy = listOf(
                GroupMessage(round = 1, role = GroupMessage.ROLE_USER, text = "旧一"),
                GroupMessage(round = 1, role = GroupMessage.ROLE_AGENT, speakerId = "a", speakerName = "主持", text = "旧二"),
            )
            File(dir, "messages-legacy-tail.json").writeText(AgentGroupCodec.encodeMessages(legacy))
            val store = AgentGroupFileStore(dir)
            assertEquals(legacy.last(), store.lastMessage("legacy-tail"))
        } finally {
            dir.deleteRecursively()
        }
    }

    private fun previewMessage(text: String) = GroupMessage(round = 1, role = GroupMessage.ROLE_USER, text = text)

    private fun checkPreview(raw: String, expected: GroupMessage, migrated: Boolean = false) {
        val dir = tempDir()
        try {
            val file = File(dir, "messages-preview.json")
            file.writeText(raw)
            val store = AgentGroupFileStore(dir)
            assertEquals(expected, store.lastMessage("preview"))
            if (migrated) {
                assertTrue(file.readText().startsWith("{"))
                assertEquals(expected, AgentGroupFileStore(dir).lastMessage("preview"))
            } else {
                assertEquals(raw, file.readText())
            }
            assertEquals(expected, store.messages("preview").lastOrNull())
            assertEquals(expected, store.lastMessage("preview"))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun previewRecognizesLargeArrayAfterLeadingWhitespaceAndMigratesIt() {
        val legacy = List(5) { previewMessage("旧".repeat(10_000) + it) }
        val raw = " \t\r\n".repeat(80) + AgentGroupCodec.encodeMessages(legacy)
        assertTrue(raw.toByteArray().size > 2 * 64 * 1024)
        checkPreview(raw, legacy.last(), migrated = true)
    }

    @Test fun previewFindsPriorRecordWhenLongTruncatedWriteStraddlesWindow() {
        val prior = previewMessage("前".repeat(AgentGroupLimits.MESSAGE_MAX))
        val partial = AgentGroupCodec.encodeMessageLine(previewMessage("后".repeat(AgentGroupLimits.MESSAGE_MAX)))
        val raw = AgentGroupCodec.encodeMessageLine(prior) + "\n" + partial.dropLast(9)
        assertTrue(raw.toByteArray().size > 64 * 1024)
        checkPreview(raw, prior)
    }

    @Test fun previewReadsMaximumEscapedTextEvenWithoutFinalNewline() {
        val newest = previewMessage("a" + "\u0001".repeat(AgentGroupLimits.MESSAGE_MAX - 2) + "z")
        val line = AgentGroupCodec.encodeMessageLine(newest)
        assertTrue(line.toByteArray().size > 64 * 1024)
        checkPreview(line + "\n", newest)
        checkPreview(AgentGroupCodec.encodeMessageLine(previewMessage("首条")) + "\r\n" + line, newest)
    }

    @Test fun previewDecodesOnlyAfterJoiningSplitUtf8AndSkipsBrokenCrLfTail() {
        val newest = previewMessage("最新🌏消息")
        val line = AgentGroupCodec.encodeMessageLine(newest)
        // Force the last block to begin inside the four-byte emoji.
        val suffix = line.substring(line.indexOf("🌏")) + "\r\n\r\n{\"text\":\""
        val padding = "x".repeat(64 * 1024 + 2 - suffix.toByteArray().size)
        checkPreview(line.substringBefore("🌏") + suffix + padding, newest)
    }

    @Test fun previewSkipsMalformedUtf8EvenWhenJsonWouldDecodeWithReplacement() {
        val dir = tempDir()
        try {
            val good = previewMessage("完整")
            val bad = AgentGroupCodec.encodeMessageLine(previewMessage("#")).toByteArray()
            bad[bad.indexOf('#'.code.toByte())] = 0xff.toByte()
            val file = File(dir, "messages-preview.json")
            file.writeText(AgentGroupCodec.encodeMessageLine(good) + "\r\n")
            file.appendBytes(bad)
            assertEquals(good, AgentGroupFileStore(dir).lastMessage("preview"))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun previewNeverTreatsWindowEdgeAsLineStartOrCachesNdjson() {
        val dir = tempDir()
        try {
            val good = previewMessage("有效记录")
            val fake = AgentGroupCodec.encodeMessageLine(previewMessage("不是独立行"))
            val file = File(dir, "messages-preview.json")
            // An oversized corrupt line ends with a JSON object exactly at the window edge.
            file.writeText(AgentGroupCodec.encodeMessageLine(good) + "\n" + "x".repeat(300_000) +
                fake + " ".repeat(64 * 1024 - fake.toByteArray().size))
            val store = AgentGroupFileStore(dir)
            assertEquals(good, store.lastMessage("preview"))
            val next = previewMessage("新记录")
            file.appendText("\n" + AgentGroupCodec.encodeMessageLine(next))
            assertEquals(next, store.lastMessage("preview"))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun ignoresCorruptForeignAndUnsafeFiles() {
        val dir = tempDir()
        try {
            dir.mkdirs()
            File(dir, "group-bad.json").writeText("{not json")
            File(dir, "group-wrongid.json").writeText(AgentGroupCodec.encodeGroup(sampleGroup("other")))
            File(dir, "group-dots..json").writeText(AgentGroupCodec.encodeGroup(sampleGroup("dots..")))
            File(dir, "messages-bad.json").writeText("[{broken")
            val good = sampleGroup("ok")
            File(dir, "group-ok.json").writeText(AgentGroupCodec.encodeGroup(good))

            val store = AgentGroupFileStore(dir)
            assertEquals(listOf("ok"), store.groups().map { it.id })
            assertEquals(good, store.group("ok"))
            assertTrue(store.messages("bad").isEmpty())
            assertNull(store.group("../escape"))
            assertTrue(store.messages("../../etc").isEmpty())

            // A temp file left by an interrupted write is never read as a group.
            File(dir, "group-ok.json.tmp").writeText("garbage")
            assertEquals(listOf("ok"), store.groups().map { it.id })

            // Unsafe ids cannot be written or read.
            var threw = false
            try {
                store.save(sampleGroup("../escape"))
            } catch (e: IllegalArgumentException) {
                threw = true
            }
            assertTrue(threw)
            assertNotNull(store.group("ok"))
        } finally {
            dir.deleteRecursively()
        }
    }
}
