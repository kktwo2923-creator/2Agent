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
