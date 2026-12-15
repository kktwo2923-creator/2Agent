package com.openminis.app.data.db

import androidx.room.withTransaction
import androidx.sqlite.db.SupportSQLiteDatabase
import com.openminis.app.data.repository.ChatRepository
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

internal class RecoveryChatDao(db: AppDatabase, dao: ChatDao) : ChatDao by dao {
    val recovery = RecoveryCheckpoint(object : RecoveryTransactions {
        override suspend fun <T> transaction(block: RecoverySql.() -> T): T = db.withTransaction {
            RoomRecoverySql(db.openHelper.writableDatabase).block()
        }
    })
}

// Keep SQL and its exact transaction boundaries testable with SQLite JDBC.
internal interface RecoveryTransactions {
    suspend fun <T> transaction(block: RecoverySql.() -> T): T
}

internal interface RecoverySql {
    fun exec(sql: String, vararg args: Any?)
    fun first(sql: String, vararg args: String): List<String?>?
}

private class RoomRecoverySql(private val db: SupportSQLiteDatabase) : RecoverySql {
    override fun exec(sql: String, vararg args: Any?) {
        if (args.isEmpty()) db.execSQL(sql) else db.execSQL(sql, args)
    }
    override fun first(sql: String, vararg args: String): List<String?>? = db.query(sql, args).use { c ->
        if (!c.moveToFirst()) null else List(c.columnCount) { if (c.isNull(it)) null else c.getString(it) }
    }
}

// Local only, not a Room entity or a backup record. Only the first write
// creates this optional table, after Room has opened and migrated the DB. No
// version/hash, entity, index on a Room table, or startup callback changes.
// The tail FK drops a checkpoint on clear/truncation or backup REPLACE.
// draft_id is an exclusive right to edit a row WE created, never an id
// selected by the caller. Deleting metadata must not delete any messages.
internal class RecoveryCheckpoint(private val store: RecoveryTransactions) {
    companion object {
        private val order = Mutex()
        private const val TABLE = "recovery_checkpoint_v1"
        private const val MAX_METADATA = 160_000
    }

    // Acquire before dispatching, so another repository's clear cannot overtake
    // an already queued save. Room provides the writer transaction and observer
    // invalidation, including for direct SQL. Never hold this across tool I/O.
    private suspend fun <T> ordered(block: RecoverySql.() -> T): T =
        order.withLock { store.transaction(block) }

    private fun RecoverySql.exists() =
        first("SELECT 1 FROM sqlite_master WHERE type='table' AND name='$TABLE'") != null

    private fun RecoverySql.ensureSlot(sid: String) {
        check(first("SELECT 1 FROM sessions WHERE id=?", sid) != null) { "Recovery session no longer exists" }
        if (!exists()) {
            exec("""CREATE TABLE IF NOT EXISTS $TABLE (
                session_id TEXT NOT NULL PRIMARY KEY REFERENCES sessions(id) ON DELETE CASCADE,
                metadata TEXT,
                anchor_id TEXT REFERENCES messages(id) ON DELETE CASCADE,
                draft_id TEXT REFERENCES messages(id) ON DELETE CASCADE
            )""")
            exec("CREATE INDEX IF NOT EXISTS index_${TABLE}_anchor ON $TABLE(anchor_id)")
            exec("CREATE INDEX IF NOT EXISTS index_${TABLE}_draft ON $TABLE(draft_id)")
        }
        exec("INSERT OR IGNORE INTO $TABLE(session_id) VALUES (?)", sid)
    }

    suspend fun save(sid: String, value: String) = ordered {
        require(value.length in 2..MAX_METADATA)
        val data = try { JSONObject(value) } catch (_: Exception) { error("Invalid recovery metadata") }
        ensureSlot(sid)
        val cp = data.optJSONObject("checkpoint")
        val row = cp?.optString("row").orEmpty()
        for (id in listOf(row, cp?.optString("result").orEmpty())) {
            if (id.isNotEmpty()) check(first("SELECT 1 FROM messages WHERE session_id=? AND id=?", sid, id) != null) {
                "Missing recovery reference"
            }
        }
        exec("""UPDATE $TABLE SET metadata=?,
            anchor_id=(SELECT id FROM messages WHERE session_id=? ORDER BY sort_order DESC LIMIT 1),
            draft_id=CASE WHEN draft_id=? THEN draft_id END WHERE session_id=?""", value, sid, row, sid)
    }

    suspend fun load(sid: String): String? = ordered {
        if (!exists()) return@ordered null
        first("SELECT metadata FROM $TABLE JOIN sessions ON sessions.id=session_id WHERE session_id=?", sid)?.single()
    }

    suspend fun clear(sid: String) = ordered {
        if (exists()) exec("DELETE FROM $TABLE WHERE session_id=?", sid)
    }

    private fun RecoverySql.requireDraft(sid: String, id: String): MessageEntity {
        check(exists())
        val row = first("""SELECT m.parts_json,m.created_at,m.sort_order,m.error_info
            FROM messages m JOIN $TABLE r ON r.session_id=m.session_id AND r.draft_id=m.id
            WHERE m.session_id=? AND m.id=? AND m.role='assistant'
            AND m.token_usage IS NULL AND m.reasoning_content IS NULL
            AND NOT EXISTS (SELECT 1 FROM messages n WHERE n.session_id=m.session_id
                AND n.sort_order>=m.sort_order AND n.id<>m.id)""", sid, id) ?: error("Recovery draft unavailable")
        return MessageEntity(id, sid, "assistant", row[0]!!, row[1]!!.toLong(),
            sortOrder = row[2]!!.toInt(), errorInfo = row[3])
    }

    private fun RecoverySql.preview(sid: String, parts: String, now: Long) {
        val preview = ChatRepository.extractTextPreview(parts)
        exec("UPDATE sessions SET last_message=COALESCE(?,last_message),updated_at=? WHERE id=?", preview, now, sid)
    }

    suspend fun text(sid: String, rowId: String?, text: String): String = ordered {
        require(text.isNotBlank() && text.length <= ChatRepository.MAX_MESSAGE_PARTS_JSON_LENGTH)
        val parts = JSONArray().put(JSONObject().put("type", "text").put("value", text)).toString()
        require(parts.length <= ChatRepository.MAX_MESSAGE_PARTS_JSON_LENGTH)
        val now = System.currentTimeMillis()
        val id = rowId ?: UUID.randomUUID().toString()
        if (rowId == null) {
            ensureSlot(sid)
            check(first("SELECT 1 FROM $TABLE WHERE session_id=? AND draft_id IS NULL", sid) != null) {
                "A recovery draft already exists"
            }
            // No REPLACE: even an id collision may not overwrite a message.
            exec("""INSERT INTO messages(id,session_id,role,parts_json,created_at,sort_order,stream_interrupt_count)
                SELECT ?,?,'assistant',?,?,COALESCE(MAX(sort_order),-1)+1,0 FROM messages WHERE session_id=?""",
                id, sid, parts, now, sid)
            exec("UPDATE $TABLE SET draft_id=?,anchor_id=? WHERE session_id=?", id, id, sid)
        } else {
            val draft = requireDraft(sid, id)
            val old = draftText(draft.partsJson)
            check(text.startsWith(old)) { "Recovery draft conflict" }
            if (text == old) return@ordered id
            exec("UPDATE messages SET parts_json=?,updated_at=? WHERE id=? AND session_id=?", parts, now, id, sid)
        }
        preview(sid, parts, now)
        id
    }

    private fun draftText(parts: String): String = try {
        val array = JSONArray(parts)
        val first = array.getJSONObject(0)
        check(array.length() == 1 && first.length() == 2 && first.getString("type") == "text")
        first.getString("value")
    } catch (_: Exception) { error("Recovery draft changed") }

    suspend fun finish(
        sid: String, rowId: String, partsJson: String, tokenUsage: String?, reasoning: String?,
    ): MessageEntity = ordered {
        require(partsJson.length <= ChatRepository.MAX_MESSAGE_PARTS_JSON_LENGTH)
        val draft = requireDraft(sid, rowId)
        draftText(draft.partsJson)
        val valid = try {
            val parts = JSONArray(partsJson)
            parts.length() > 0 && (0 until parts.length()).all { i ->
                val part = parts.getJSONObject(i)
                when (part.getString("type")) {
                    "text" -> part.opt("value") is String
                    "toolUse" -> part.opt("value") is JSONObject
                    else -> false
                }
            }
        } catch (_: Exception) { false }
        require(valid) { "Invalid assistant parts" }
        val now = System.currentTimeMillis()
        exec("""UPDATE messages SET parts_json=?,token_usage=?,reasoning_content=?,updated_at=?
            WHERE id=? AND session_id=? AND role='assistant'""", partsJson, tokenUsage, reasoning, now, rowId, sid)
        exec("UPDATE $TABLE SET draft_id=NULL WHERE session_id=?", sid)
        preview(sid, partsJson, now)
        draft.copy(partsJson = partsJson, tokenUsage = tokenUsage, reasoningContent = reasoning, updatedAt = now)
    }
}
