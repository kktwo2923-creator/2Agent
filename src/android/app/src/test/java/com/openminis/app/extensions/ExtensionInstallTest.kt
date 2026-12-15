package com.openminis.app.extensions

import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.nio.file.Files

class ExtensionInstallTest {
    private val skill = SkillListing("org/repo", "d", "my-example", "read me", mapOf(
        "SKILL.md" to "doc".toByteArray(), "scripts/file.txt" to byteArrayOf(7, 4, 3)))
    private val newer = skill.copy(files = mapOf("SKILL.md" to "new doc".toByteArray()))
    private val plugin = PluginListing("org/plugins", "cloud", "sample", "desc", "v1", mapOf(
        "first" to "https://first.example.org/mcp", "next" to "https://next.example.org/mcp"))
    private fun isolated(run: (File) -> Unit) {
        val temp = Files.createTempDirectory("extensions").toFile()
        try { run(File(temp, "skills")) } finally { temp.deleteRecursively() }
    }
    @Test fun companionBytesAndReplacement() = isolated { dir ->
        ExtensionFiles.install(dir, skill, null) { assertTrue(File(dir, "my-example/SKILL.md").isFile) }
        val nested = File(dir, "my-example/scripts/file.txt")
        assertArrayEquals(byteArrayOf(7,4,3), nested.readBytes())
        ExtensionFiles.install(dir, newer, ExtensionFiles.receipt(skill)) {}
        assertFalse(nested.exists())
        assertEquals("new doc", File(dir,"my-example/SKILL.md").readText())
    }
    @Test fun failurePreservesPreviousVersion() = isolated { dir ->
        ExtensionFiles.install(dir, skill, null) {}
        assertThrows(IllegalStateException::class.java) {
            ExtensionFiles.install(dir, newer, ExtensionFiles.receipt(skill)) { error("simulated db failure") }
        }
        assertEquals("doc", File(dir,"my-example/SKILL.md").readText())
        assertEquals(1, dir.parentFile!!.list()!!.size)
    }
    @Test fun existingSkillsOtherSourcesAndEditsCannotBeOverwritten() = isolated { dir ->
        ExtensionFiles.install(dir, skill, null) {}
        assertThrows(IllegalStateException::class.java) { ExtensionFiles.install(dir, newer, null) {} }
        assertThrows(IllegalArgumentException::class.java) { ExtensionFiles.install(dir, newer.copy(path="other"), ExtensionFiles.receipt(skill)) {} }
        val edit = File(dir,"my-example/note"); edit.writeText("private")
        assertThrows(IllegalArgumentException::class.java) { ExtensionFiles.install(dir, newer, ExtensionFiles.receipt(skill)) {} }
        assertEquals("private", edit.readText())
    }
    @Test fun escapeAndMissingManifestRejected() = isolated { dir ->
        for (s in listOf(skill.copy(name=".."), skill.copy(files=emptyMap()), skill.copy(files=skill.files + ("../x" to byteArrayOf(4))))) {
            assertThrows(IllegalArgumentException::class.java) { ExtensionFiles.install(dir,s,null) {} }
        }
        assertTrue(dir.list().isNullOrEmpty())
    }
    @Test fun pluginRegistrationToggleUpdateAndRemoval() {
        val on = PluginManager.changes(plugin, null)
        assertEquals(2, on.size); assertTrue(on.all { it.enabled && it.command == null && it.headers.isEmpty() && it.oauth == null })
        val active = PluginManager.installed(on).single()
        assertTrue(active.active); assertTrue(active.matches(plugin))
        val off = PluginManager.installed(PluginManager.changes(plugin,active,false)).single()
        assertFalse(off.active)
        val edited = plugin.copy(servers = mapOf("first" to "https://new.example.org"))
        val update = PluginManager.changes(edited, off)
        assertEquals(on.first().id,update.single().id);assertFalse(update.single().enabled)
        assertEquals(edited.servers,PluginManager.installed(update).single().item.servers)
        assertTrue(PluginManager.changes(null,active).isEmpty())
    }
    @Test fun manualServersAndDifferentPublishersAreNotOwned() {
        val on = PluginManager.changes(plugin,null)
        assertTrue(PluginManager.installed(on.map { it.copy(market = null) }).isEmpty())
        assertTrue(PluginManager.installed(on.map { it.copy(url = "https://local.example.org") }).isEmpty())
        val other = plugin.copy(repo="fork/plugins")
        assertNotEquals(on.first().id,PluginManager.changes(other,null).first().id)
        assertThrows(IllegalArgumentException::class.java) { PluginManager.changes(other,PluginManager.installed(on).single()) }
    }
}
