package com.openminis.app.data

import com.openminis.app.data.db.RecoveryCheckpoint
import com.openminis.app.data.db.RecoverySql
import com.openminis.app.data.db.RecoveryTransactions
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.json.JSONArray
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.sql.DriverManager
import java.sql.SQLException

// Production SQL and transaction boundaries, without Android or generated DAOs.
class RecoveryCheckpointTest {
    private val file = File.createTempFile("recovery", ".db")
    private var db = DriverManager.getConnection("jdbc:sqlite:$file")
    private val sql = object : RecoverySql {
        override fun exec(sql: String, vararg args: Any?) {
            db.prepareStatement(sql).use { st ->
                args.forEachIndexed { i, arg -> st.setObject(i + 1, arg) }
                st.execute()
            }
        }
        override fun first(sql: String, vararg args: String): List<String?>? = db.prepareStatement(sql).use { st ->
            args.forEachIndexed { i, arg -> st.setString(i + 1, arg) }
            st.executeQuery().use { rs ->
                if (!rs.next()) null else List(rs.metaData.columnCount) { rs.getString(it + 1) }
            }
        }
    }
    private fun store() = RecoveryCheckpoint(object : RecoveryTransactions {
        override suspend fun <T> transaction(block: RecoverySql.() -> T): T {
            yield() // like dispatch to Room's writer
            db.autoCommit = false
            try {
                return sql.block().also { db.commit() }
            } catch (e: Throwable) {
                db.rollback(); throw e
            } finally { db.autoCommit = true }
        }
    })
    private val cp = store()
    private val goal = """{"goal":{"target":"one"}}"""
    private val question = """[{"type":"text","value":"question"}]"""
    private fun scalar(q: String) = sql.first(q)?.single()
    private fun count() = scalar("SELECT count(*) FROM messages")

    @Before fun open() {
        sql.exec("PRAGMA foreign_keys=ON")
        sql.exec("PRAGMA user_version=18")
        sql.exec("CREATE TABLE sessions(id TEXT NOT NULL PRIMARY KEY, last_message TEXT, updated_at INTEGER)")
        sql.exec("""CREATE TABLE messages(id TEXT NOT NULL PRIMARY KEY,
            session_id TEXT NOT NULL REFERENCES sessions(id) ON DELETE CASCADE,
            role TEXT NOT NULL, parts_json TEXT NOT NULL, created_at INTEGER NOT NULL,
            sort_order INTEGER NOT NULL, stream_interrupt_count INTEGER NOT NULL,
            updated_at INTEGER, token_usage TEXT, reasoning_content TEXT, error_info TEXT)""")
        sql.exec("INSERT INTO sessions(id) VALUES ('a'),('b')")
        sql.exec("INSERT INTO messages VALUES ('u','a','user',?,1,0,0,NULL,NULL,NULL,NULL)", question)
    }
    @After fun close() { db.close(); file.delete() }

    private suspend fun rejected(block: suspend () -> Unit) {
        try { block() } catch (_: IllegalStateException) { return }
        throw AssertionError("Expected stale or unrelated row to be refused")
    }

    @Test fun `lazy local metadata survives reopen and serializes across instances`() = runBlocking {
        assertNull(cp.load("a"))
        cp.clear("a")
        assertEquals("0", scalar("SELECT count(*) FROM sqlite_master WHERE name='recovery_checkpoint_v1'"))
        cp.save("a", goal)
        assertNull(scalar("SELECT last_message FROM sessions WHERE id='a'"))
        assertEquals("1", count())
        db.close(); db = DriverManager.getConnection("jdbc:sqlite:$file")
        sql.exec("PRAGMA foreign_keys=ON")
        val other = store()
        assertEquals(goal, other.load("a"))
        assertEquals("18", scalar("PRAGMA user_version"))
        assertEquals("ok", scalar("PRAGMA integrity_check"))
        val first = launch(start = CoroutineStart.UNDISPATCHED) { cp.save("a", "{}") }
        other.clear("a")
        first.join()
        assertNull(cp.load("a"))
    }

    @Test fun `delete cascades and late writes never recreate the parent`() = runBlocking {
        cp.save("a", goal); cp.save("b", goal)
        val id = cp.text("a", null, "draft")
        sql.exec("DELETE FROM sessions WHERE id='a'")
        assertNull(cp.load("a"))
        rejected { cp.save("a", goal) }
        rejected { cp.text("a", null, "late") }
        rejected { cp.finish("a", id, question, null, null) }
        assertEquals("0", count())
        assertEquals(goal, cp.load("b"))
        assertEquals("1", scalar("SELECT count(*) FROM recovery_checkpoint_v1"))
        assertNull(sql.first("PRAGMA foreign_key_check"))
    }

    @Test fun `one assistant row through incremental updates and tool completion`() = runBlocking {
        val prefix = "你好\n\"quoted\""
        val row = cp.text("a", null, prefix)
        val meta = """{"checkpoint":{"row":"$row","phase":"model"}}"""
        cp.save("a", meta)
        assertEquals(row, store().text("a", row, "$prefix!"))
        val json = scalar("SELECT parts_json FROM messages WHERE role='assistant'")!!
        assertEquals("$prefix!", JSONArray(json).getJSONObject(0).getString("value"))
        assertEquals(meta, scalar("SELECT metadata FROM recovery_checkpoint_v1"))
        rejected { cp.text("a", row, prefix) }
        rejected { cp.text("a", null, "duplicate") }
        val parts = json.dropLast(1) + """,{"type":"toolUse","value":{"name":"test","toolUseId":"1","input":"{}"}}]"""
        val usage = """{"outputTokens":5}"""
        val saved = cp.finish("a", row, parts, usage, "thinking")
        assertEquals(row, saved.id)
        assertEquals(1, saved.sortOrder)
        assertEquals(listOf(parts, usage, "thinking"), sql.first(
            "SELECT parts_json,token_usage,reasoning_content FROM messages WHERE id=?", row))
        rejected { cp.finish("a", row, parts, null, null) }
        rejected { cp.text("a", row, "$prefix!!") }
        cp.clear("a")
        assertEquals("2", count())
    }

    @Test fun `foreign, normal and truncated rows are never edit targets`() = runBlocking {
        sql.exec("INSERT INTO messages VALUES ('reply','a','assistant',?,1,1,0,NULL,NULL,NULL,NULL)", question)
        cp.save("a", goal)
        for (id in listOf("u", "reply", "missing")) {
            rejected { cp.text("a", id, "question plus") }
            rejected { cp.finish("a", id, question, null, null) }
        }
        val id = cp.text("a", null, "draft")
        rejected { cp.text("b", id, "draft more") }
        rejected { cp.finish("b", id, question, null, null) }
        sql.exec("INSERT INTO messages VALUES ('next','a','user',?,2,3,0,NULL,NULL,NULL,NULL)", question)
        rejected { cp.text("a", id, "draft more") }
        sql.exec("DELETE FROM messages WHERE session_id='a' AND sort_order>=2")
        assertNull(cp.load("a"))
        rejected { cp.text("a", id, "draft more") }
        rejected { cp.save("a", """{"checkpoint":{"row":"$id"}}""") }
        assertEquals("2", count())
        cp.save("a", goal)
        sql.exec("DELETE FROM messages WHERE session_id='a'")
        assertNull(cp.load("a"))
    }

    @Test fun `backup replacement revokes edit rights even with the same row id`() = runBlocking {
        val id = cp.text("a", null, "draft")
        sql.exec("INSERT OR REPLACE INTO messages VALUES (?,'a','assistant',?,1,1,0,NULL,NULL,NULL,NULL)", id, question)
        rejected { cp.finish("a", id, question, "{}", null) }
        assertNull(scalar("SELECT token_usage FROM messages WHERE role='assistant'"))
    }

    @Test fun `failed preview transaction rolls back draft and ownership`() = runBlocking {
        cp.save("a", goal)
        sql.exec("CREATE TRIGGER fail_preview BEFORE UPDATE ON sessions BEGIN SELECT RAISE(ABORT, 'full'); END")
        val error = runCatching { cp.text("a", null, "draft") }.exceptionOrNull()
        sql.exec("DROP TRIGGER fail_preview")
        assertTrue(error is SQLException)
        assertEquals("1", count())
        assertEquals(goal, cp.load("a"))
        assertTrue(cp.text("a", null, "draft").isNotBlank())
    }
}
