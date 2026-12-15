package com.openminis.app.data.repository

import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class MemoryContractTest {
    @get:Rule val files = TemporaryFolder()
    private val repo by lazy { MemoryRepository(files.root) }
    private val day = "2024-02-29.md"
    private val wide = "汉🧩".repeat(5200) // 15,600 UTF-16 units, 36,400 UTF-8 bytes

    private fun seed(name: String, text: String) = files.newFile(name).apply { writeText(text) }
    private fun entry(second: Int, body: String) = "<!-- 2024-02-29 12:00:0$second -->\n$body\n\n"

    private fun bounded(text: String) {
        val bytes = text.toByteArray(Charsets.UTF_8).size
        assertTrue("Entire result including headers and notes: $bytes bytes", bytes <= 30 * 1024)
        assertTrue("Broken surrogate pair", Charsets.UTF_8.newEncoder().canEncode(text))
    }

    @Test fun onlyDailyLogsAndExplicitlyRequestedGlobalAreSearchable() {
        seed(day, entry(1, "scopeKey DAY_PROOF"))
        seed("GLOBAL.md", "scopeKey GLOBAL_PROOF")
        for (name in listOf("SOUL.md", "GLOBAL.minis.md", "2024-02-29.minis.md", "notes.md", "2023-02-29.md")) {
            seed(name, "scopeKey EXCLUDED_PROOF")
        }
        for (scope in listOf("daily", "all")) for (query in listOf("scopekey", "")) {
            val result = repo.getMemory(query, scope)
            assertTrue(result.contains("DAY_PROOF"))
            assertEquals(scope == "all", result.contains("GLOBAL_PROOF"))
            assertFalse("$scope / $query", result.contains("EXCLUDED_PROOF"))
        }
    }

    @Test fun settingsDoesNotOfferPersonaOrBackupsAsDailyLogs() {
        seed(day, entry(1, "ordinary"))
        seed("SOUL.md", "persona")
        seed("2024-02-29.minis.md", "backup")
        seed("notes.md", "other")
        assertEquals(listOf("GLOBAL.md", day), repo.listAllFiles().map { it.name })
    }

    @Test fun keywordsCanBeFarApartInsideOneEntry() {
        val middle = "intermediate line\n".repeat(9)
        seed(day, entry(1, "Orchid FIRST_PROOF\n${middle}琥珀 LAST_PROOF"))
        val result = repo.getMemory("琥珀  ORCHID", "daily")
        // A no-hit diagnostic may echo both query terms, but never these witnesses.
        assertTrue(result.contains("FIRST_PROOF"))
        assertTrue(result.contains("LAST_PROOF"))
    }

    @Test fun adjacentEntriesCannotJointlySatisfyAnd() {
        seed(day, entry(2, "Orchid LEFT_PROOF") + entry(1, "琥珀 RIGHT_PROOF"))
        val result = repo.getMemory("orchid 琥珀", "daily")
        assertFalse(result.contains("LEFT_PROOF"))
        assertFalse(result.contains("RIGHT_PROOF"))
    }

    @Test fun hitContextStopsAtBothEntryBoundaries() {
        val log = entry(3, "NEW_NEIGHBOR") + entry(2, "Falcon HIT_PROOF") + entry(1, "OLD_NEIGHBOR")
        seed(day, log.replace("\n", "\r\n"))
        val result = repo.getMemory("falcon", "daily")
        assertTrue(result.contains("HIT_PROOF"))
        assertFalse(result.contains("NEW_NEIGHBOR"))
        assertFalse(result.contains("OLD_NEIGHBOR"))
    }

    @Test fun previewLimitDoesNotLimitSearchOfLegacyPlainText() {
        seed(day, "legacy line\n".repeat(600) + "Lantern DEEP_PROOF")
        assertFalse(repo.getMemory("", "daily").contains("DEEP_PROOF"))
        assertTrue(repo.getMemory("lantern", "daily").contains("DEEP_PROOF"))
    }

    @Test fun oversizedLineKeepsTheRealHitBeyondTheByteLimit() {
        seed(day, entry(1, "$wide Quasar LATE_PROOF $wide"))
        val result = repo.getMemory("quasar", "daily")
        assertTrue(result.contains("Quasar"))
        assertTrue(result.contains("LATE_PROOF"))
        bounded(result)
    }

    @Test fun oversizedDumpStaysWithinWireBudget() {
        seed(day, entry(1, "HEAD_PROOF $wide"))
        val result = repo.getMemory("", "daily")
        assertTrue(result.contains("HEAD_PROOF"))
        bounded(result)
    }

    @Test fun budgetAppliesToTheCombinedResponseNotEachFile() {
        val padding = "字".repeat(5115)
        seed(day, "Kite DAY_OK $padding")
        seed("GLOBAL.md", "Kite GLOBAL_OK $padding")
        // Body bytes alone fit, leaving fewer bytes than two source labels.
        for (query in listOf("kite", "")) {
            val result = repo.getMemory(query, "all")
            assertTrue(result.contains("DAY_OK") || result.contains("GLOBAL_OK"))
            bounded(result)
        }
    }

    @Test fun globalPromptIsBoundedWithoutTruncatingTheEditableFile() {
        val full = "PREF_PROOF $wide"
        seed("GLOBAL.md", full)
        val fragment = repo.loadGlobalMemoryFragment().orEmpty()
        assertTrue(fragment.contains("PREF_PROOF"))
        bounded(fragment)
        assertEquals(full, repo.loadGlobalMd())
    }

    @Test fun sameSizeSameTimeEditIsVisibleOnNextRead() {
        val path = seed("GLOBAL.md", "key BEFORE").toPath()
        val stamp = Files.getLastModifiedTime(path)
        assertTrue(repo.loadGlobalMemoryFragment().orEmpty().contains("BEFORE"))
        assertTrue(repo.getMemory("key", "all").contains("BEFORE"))
        Files.write(path, "key AFTER!".toByteArray(Charsets.UTF_8))
        Files.setLastModifiedTime(path, stamp)
        for (result in listOf(repo.loadGlobalMemoryFragment().orEmpty(), repo.getMemory("key", "all"))) {
            assertTrue(result.contains("AFTER!"))
            assertFalse(result.contains("BEFORE"))
        }
    }
}
