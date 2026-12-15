package com.openminis.app.data

import com.openminis.app.data.repository.MCPRepository
import com.openminis.app.data.repository.SessionEnablement
import com.openminis.app.data.repository.SkillRepository
import com.openminis.app.ui.chat.mapSlashMatches
import com.openminis.app.ui.chat.slashTokenOverInput
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.sql.DriverManager

class SessionEnablement57Test {
    private data class Item(val id: String, val enabled: Boolean)

    @Test fun skillBatchMatchesPointLookups() {
        checkBatch("session_skill_overrides", "skill_id", SkillRepository.SESSION_OVERRIDES_SQL)
    }

    @Test fun mcpBatchMatchesPointLookups() {
        checkBatch("mcp_session_overrides", "mcp_id", MCPRepository.SESSION_OVERRIDES_SQL)
    }

    private fun checkBatch(table: String, column: String, sql: String) {
        DriverManager.getConnection("jdbc:sqlite::memory:").use { db ->
            db.createStatement().use { st ->
                st.execute("CREATE TABLE $table (session_id TEXT NOT NULL, $column TEXT NOT NULL, " +
                    "is_enabled INTEGER NOT NULL, PRIMARY KEY (session_id, $column))")
                st.execute("INSERT INTO $table VALUES ('draft','A',0),('draft','a',1)," +
                    "('draft','stale',1),('draft','bad',2),('other','A',1),('other','a',0)")
            }
            // Non-alphabetic order, case-sensitive IDs, duplicate imported IDs, >999 candidates.
            val items = listOf(Item("a", false), Item("Z", false), Item("A", true), Item("bad", true),
                Item("Z", true), Item("keep", true), Item("keep", false)) +
                List(1024) { Item("s$it", it % 2 == 0) }

            fun compare(session: String, catalog: List<Item> = items) {
                val old = "SELECT is_enabled FROM $table WHERE session_id=? AND $column=?"
                val expected = db.prepareStatement(old).use { point ->
                    point.setString(1, session)
                    catalog.filter { item ->
                        point.setString(2, item.id)
                        point.executeQuery().use { rs ->
                            if (rs.next()) rs.getInt(1) == 1 else catalog.first { it.id == item.id }.enabled
                        }
                    }
                }
                var queries = 0
                val actual = SessionEnablement.filter(catalog, Item::id, Item::enabled) { out ->
                    db.prepareStatement(sql).use { batch ->
                        batch.setString(1, session)
                        queries++
                        batch.executeQuery().use { rs ->
                            while (rs.next()) out[rs.getString(1)] = rs.getInt(2) == 1
                        }
                    }
                }
                assertEquals(if (catalog.isEmpty()) 0 else 1, queries)
                assertEquals(expected, actual)
            }

            compare("draft", emptyList())
            compare("draft")
            compare("other")
            compare("no'rows")
            db.createStatement().use { it.execute("UPDATE $table SET session_id='real' WHERE session_id='draft'") }
            compare("draft")
            compare("real")
            db.createStatement().use { it.execute("DELETE FROM $table WHERE session_id='real'") }
            compare("real", items.map { it.copy(enabled = !it.enabled) })
        }
    }

    @Test fun readFailureDiscardsPartialGrantsAndDoesNotFallBackToGlobal() {
        val catalog = listOf(Item("on", true), Item("off", false))
        val failed = SessionEnablement.filter(catalog, Item::id, Item::enabled) {
            it["off"] = true
            error("cursor interrupted before reading a denial")
        }
        assertTrue(failed.isEmpty())
        val recovered = SessionEnablement.filter(catalog, Item::id, Item::enabled) {}
        assertEquals(listOf(catalog.first()), recovered)
    }

    @Test fun slashMatchesHaveStableOldOrderAndOnlyMatchedRowsAreBuilt() {
        val entries = listOf("Zeta", "Beta", "beta", "BETA", "İ", "I", "ı", "插件", "ΟΣ", "ΟΣΑ").withIndex().toList()
        for (filter in listOf("", "et", "beta", "i", "i\u0307", "件", "ς", "σ", "absent")) {
            val old = entries.sortedBy { it.value.lowercase() }.filter { it.value.lowercase().contains(filter) }
            var folds = 0
            var rows = 0
            val actual = entries.mapSlashMatches(filter, { folds++; it.value }) { rows++; it }
            assertEquals(old, actual)
            assertEquals(entries.size, folds)
            assertEquals(old.size, rows)
        }
    }

    @Test fun overInputTokenStillStopsAtFirstWhitespace() {
        for (slash in listOf("/", "／")) {
            for (rest in listOf("", "原文", "a\tb", " first", "命令\u3000正文", "foo\nbar", "x " + "字".repeat(100_000))) {
                assertEquals(rest.takeWhile { !it.isWhitespace() }, slashTokenOverInput(slash + rest))
            }
        }
    }
}
