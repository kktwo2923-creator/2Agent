package com.openminis.app.extensions

import okhttp3.OkHttpClient
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class SkillMarketTest {
    private val market = SkillMarket(OkHttpClient())
    private val md = "\uFEFF---\r\nname: \"same\"\r\ndescription: >-\r\n  分析\r\n  data\r\n---\r\n正文".toByteArray()
    private val doc = "r/SKILL.md" to md

    private fun zip(vararg files: Pair<String, ByteArray>, stored: Boolean = false): ByteArray {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { writer ->
            writer.setComment("abcdef0123456789")
            for ((path, bytes) in files) {
                val entry = ZipEntry(path)
                if (stored) {
                    entry.method = ZipEntry.STORED
                    entry.size = bytes.size.toLong()
                    entry.crc = CRC32().apply { update(bytes) }.value
                }
                writer.putNextEntry(entry)
                writer.write(bytes)
                writer.closeEntry()
            }
        }
        return out.toByteArray()
    }

    private fun read(data: ByteArray) = market.readMarket("user/repo") { data }
    private fun refused(data: ByteArray) = assertThrows(IOException::class.java) { read(data) }

    @Test fun arbitraryDepthKeepsAllChildrenAndDoesNotMixSiblingNames() {
        val prefix = "r/a/.curated/deep/"
        val bin = byteArrayOf(0, -1, 9)
        val rows = read(zip(
            "r/" to byteArrayOf(), "${prefix}assets/示 例.bin" to bin,
            "${prefix}SKILL.md" to md, "${prefix}scripts/empty" to byteArrayOf(),
            "${prefix}child/SKILL.md" to md, "r/a/.curated/deeper/x" to bin,
            "r/readme" to bin, doc,
        ))
        assertEquals(listOf("", "a/.curated/deep", "a/.curated/deep/child"), rows.map { it.path })
        assertTrue(rows.all { it.name == "\"same\"" && it.description == "分析 data" && it.repo == "user/repo" })
        val files = rows[1].files
        assertEquals(setOf("SKILL.md", "scripts/empty", "assets/示 例.bin", "child/SKILL.md"), files.keys)
        assertArrayEquals(md, files["SKILL.md"])
        assertArrayEquals(bin, files["assets/示 例.bin"])
        assertSame(files["child/SKILL.md"], rows[2].files["SKILL.md"])
        assertEquals(7, rows.first().files.size)
    }

    @Test fun onePublicSnapshotPerSourceEvenWithSamePath() {
        val sources = listOf("OpenMinis/MinisSkills", "anthropics/skills", "openai/skills", "my-org/custom_1.2")
        val urls = mutableListOf<String>()
        val rows = sources.map { repo ->
            market.readMarket(" $repo ") { url ->
                urls += url
                zip("skills-HEAD/example/SKILL.md" to repo.toByteArray(), stored = true)
            }.single()
        }
        assertEquals(sources.map { "https://codeload.github.com/$it/zip/HEAD" }, urls)
        assertEquals(sources, rows.map { it.repo })
        assertTrue(rows.all { it.name == "example" && it.path == "example" })
        assertEquals(sources, rows.map { it.files.getValue("SKILL.md").decodeToString() })
    }

    @Test fun malformedReposNeverReachTheNetwork() {
        var called = false
        for (source in listOf("a/..", "a/.", "a/b.git", "a/b/main", "https://github.com/a/b", "a/x?z", "@a/b", "a/%2F", "a/", "")) {
            assertThrows(IOException::class.java) { market.readMarket(source) { called = true; zip(doc) } }
        }
        assertFalse(called)
    }

    @Test fun rejectsUnsafeOrAmbiguousPathsEvenOutsideSelectedFolder() {
        for (path in listOf("/r/x", "../x", "r/../x", "r/./x", "r//x", "r/..\\x", "r/C:/x", "r/a\u0000b",
            "r/a/ /x", "r/skill.md", "r/SKILL.md/x", "r/.git/config", "other/readme")) {
            refused(zip(doc, path to md))
        }
        refused(zip(doc, "r/café/x" to md, "r/cafe\u0301/x" to md))
    }

    private fun directory(bytes: ByteArray) = (0..bytes.size - 4).first {
        bytes[it] == 80.toByte() && bytes[it + 1] == 75.toByte() &&
            bytes[it + 2] == 1.toByte() && bytes[it + 3] == 2.toByte()
    }

    @Test fun requiresCompleteZipAndMatchingCentralDirectory() {
        val good = zip(doc, stored = true)
        val index = directory(good)
        refused(good.copyOf(index))
        refused(good.copyOf(good.size - 1))
        refused(good.copyOf().apply { this[index + 46] = 'x'.code.toByte() })
        refused(good.copyOf().apply { this[index + 41] = 0xa1.toByte() }) // Unix symlink
        refused(good.copyOf().apply { this[index - 1] = 0 }) // corrupt payload, bad CRC
        refused("<html>error</html>".toByteArray())
    }

    @Test fun rejectsOversizedOrDishonestEntriesWithoutPartialRows() {
        val large = ByteArray(256 * 1024 + 1)
        refused(zip(doc, "r/b/SKILL.md" to large))
        val forged = zip(doc, "r/file" to large)
        val index = directory(forged)
        val second = index + 46 + doc.first.length
        // Both the central directory and the streaming descriptor claim a one-byte output.
        for (pos in listOf(second + 24, index - 4)) {
            for (i in 0..3) forged[pos + i] = if (i == 0) 1 else 0
        }
        refused(forged)
        val data = ByteArray(1024 * 1024)
        refused(zip(doc, *Array(32) { "r/$it" to data }))
    }

    @Test fun refusesMissingOrUnreadableManifests() {
        refused(zip("r/readme" to md))
        refused(zip("r/SKILL.md" to byteArrayOf(-1)))
        refused(zip("r/SKILL.md" to "---\nname: broken".toByteArray()))
        refused(zip("r/SKILL.md" to byteArrayOf()))
    }
}
