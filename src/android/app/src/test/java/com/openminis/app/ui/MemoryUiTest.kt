package com.openminis.app.ui

import com.openminis.app.ProductionSources
import com.openminis.app.data.repository.MemoryRepository.MemoryFileInfo
import com.openminis.app.data.repository.MemoryRepository.PromptSource
import com.openminis.app.ui.chat.memorySourceRows
import com.openminis.app.ui.settings.filterMemoryFiles
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class MemoryUiTest {
    @Test fun disabledDoesNotRequestMemorySources() {
        val rows = memorySourceRows(false) { error("Memory is disabled") }
        assertEquals(listOf("SOUL.md"), rows.map { it.fileName })
        assertNull(rows.single().source)
    }

    @Test fun emptyGlobalCanBeCreatedButIsNotAPromptSource() {
        val rows = memorySourceRows(true) { emptyList() }
        assertEquals(listOf("SOUL.md", "GLOBAL.md"), rows.map { it.fileName })
        assertNull(rows.last().source)
    }

    @Test fun sourceMetadataAndOrderAreExactlyThoseOfTheRepository() {
        val sources = listOf(
            PromptSource("GLOBAL.md", 12, 12L, false),
            PromptSource("2026-03-11.md", 27, 27L, false),
            PromptSource("2026-03-15.md", 40, 5_000_000_000L, true),
            PromptSource("2026-03-19.md", 4, 4L, false),
        )
        var calls = 0
        val rows = memorySourceRows(true) { calls++; sources }
        assertEquals(1, calls)
        assertEquals(listOf("SOUL.md") + sources.map { it.fileName }, rows.map { it.fileName })
        assertEquals(sources, rows.drop(1).map { it.source })
        assertEquals(listOf("SOUL.md", "GLOBAL.md", "2026-03-19.md"),
            memorySourceRows(true) { sources.takeLast(1) }.map { it.fileName })
    }

    @Test fun filterIsLocalStableAndLimitedToNamesAndPreviews() {
        val files = listOf(
            MemoryFileInfo("GLOBAL.md", true, "not searchable", "1 KB", "Tea and coffee"),
            MemoryFileInfo("2026-04-04.md", false, "", "", "茶与咖啡"),
            MemoryFileInfo("2026-04-01.md", false, "", "", "TEA"),
        )
        assertSame(files, filterMemoryFiles(files, "  "))
        assertEquals(files.take(1), filterMemoryFiles(files, " global.MD "))
        assertEquals(files.drop(1), filterMemoryFiles(files, "04-0"))
        assertEquals(listOf(files.first(), files.last()), filterMemoryFiles(files, "tea"))
        assertEquals(listOf(files[1]), filterMemoryFiles(files, "咖啡"))
        assertTrue(filterMemoryFiles(files, "not searchable").isEmpty())
        assertTrue(filterMemoryFiles(files, "1 KB").isEmpty())
        assertTrue(filterMemoryFiles(emptyList(), "tea").isEmpty())
    }

    @Test fun bothEditorsUseTheWholeDocumentAndTheSameGuardedSave() {
        val chat = ProductionSources.read("ui/chat/SessionMemorySheet.kt")
        val settings = ProductionSources.read("ui/settings/MemoryManagementScreen.kt")
        for (screen in listOf(chat, settings)) {
            assertTrue(screen.contains("rememberMemoryDocument(memoryRepository,"))
            assertTrue(screen.contains("MemorySaveStatus(document)"))
            assertFalse(screen.contains(".saveFile("))
        }
        assertFalse(chat.contains("listAllFiles("))
        assertFalse(chat.contains("loadGlobalMd("))
        assertTrue(settings.contains("withContext(Dispatchers.IO) { repository.readFile(name) }"))
        assertTrue(settings.contains("repository.saveIfUnchanged(name, expected, submitted)"))
        assertTrue(settings.contains("R.string.memory_filter_no_match"))
        assertTrue(settings.contains("R.string.memory_empty_title"))
    }
}
