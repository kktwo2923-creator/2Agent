package com.openminis.app.extensions

import com.openminis.app.data.repository.SkillRepository
import okhttp3.Authenticator
import okhttp3.CookieJar
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.InterruptedIOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.CharacterCodingException
import java.text.Normalizer
import java.util.concurrent.TimeUnit
import java.util.zip.ZipInputStream

/** Identify rows by (repo, path), not name. The repository root has path "".
 * Treat payloads as read-only: nested skills share their bytes with the parent. */
internal data class SkillListing(
    val repo: String,
    val path: String,
    val name: String,
    val description: String,
    val files: Map<String, ByteArray>,
)

/** Blocking IO. One public default-branch snapshot, no API quota, no disk or install side effects. */
internal class SkillMarket(private val client: OkHttpClient) {
    fun browse(repo: String): List<SkillListing> = readMarket(repo) { url ->
        // Keep the configured route/proxy but do not send provider credentials or cookies.
        val http = client.newBuilder().apply {
            interceptors().clear()
            networkInterceptors().clear()
        }.authenticator(Authenticator.NONE).cookieJar(CookieJar.NO_COOKIES).cache(null)
            .followRedirects(false).followSslRedirects(false)
            .callTimeout(60, TimeUnit.SECONDS).build()
        val request = Request.Builder().url(url).header("Accept-Encoding", "identity").build()
        try {
            http.newCall(request).execute().use { response ->
                when (response.code) {
                    200 -> Unit
                    404 -> reject("找不到公开仓库，请确认 owner/repo 和默认分支")
                    403, 429 -> reject("GitHub 拒绝访问或限流，请稍后再试")
                    else -> reject("技能源下载失败：HTTP ${response.code}（不跟随重定向）")
                }
                val body = response.body ?: reject("技能源响应为空")
                val size = body.contentLength()
                val source = body.source()
                if (size > MAX_ZIP || source.request(MAX_ZIP + 1L)) reject(TOO_LARGE)
                source.readByteArray().also {
                    if (size >= 0 && size != it.size.toLong()) reject(BROKEN)
                }
            }
        } catch (e: MarketError) {
            throw e
        } catch (e: InterruptedIOException) {
            throw IOException("技能源下载超时或已中断，请重试", e)
        } catch (e: IOException) {
            throw IOException("技能源下载失败，请检查网络或稍后重试", e)
        }
    }

    internal fun readMarket(input: String, download: (String) -> ByteArray): List<SkillListing> {
        val repo = input.trim()
        val project = repo.substringAfter('/')
        if (!REPO.matches(repo) || project.all { it == '.' } || project.endsWith(".git", true)) {
            reject("请输入 GitHub 公开仓库 owner/repo，不含网址、分支或 .git 后缀")
        }
        val zip = download("https://codeload.github.com/$repo/zip/HEAD")
        if (zip.size > MAX_ZIP) reject(TOO_LARGE)
        return try {
            readSnapshot(repo, zip)
        } catch (e: MarketError) {
            throw e
        } catch (e: CharacterCodingException) {
            throw IOException("技能源文件名或 SKILL.md 不是有效的 UTF-8", e)
        } catch (e: IOException) {
            throw IOException(BROKEN, e)
        } catch (e: IllegalArgumentException) {
            throw IOException(BROKEN, e)
        }
    }

    private class MarketError(message: String) : IOException(message)
    private fun reject(reason: String): Nothing = throw MarketError(reason)

    private companion object {
        val REPO = Regex("[A-Za-z0-9](?:[A-Za-z0-9-]{0,37}[A-Za-z0-9])?/[A-Za-z0-9_.-]{1,100}")
        const val MAX_ZIP = 16 * 1024 * 1024
        const val MAX_TOTAL = 32 * 1024 * 1024
        const val MAX_FILE = 8 * 1024 * 1024
        const val MAX_MD = 256 * 1024
        const val TOO_LARGE = "仓库 ZIP 超过 16 MiB，请选择更小的技能源"
        const val BROKEN = "仓库 ZIP 不完整、已损坏或格式不受支持，请重试或更换技能源"
    }

    private fun checkPath(path: String) {
        val parts = path.split('/')
        if (parts.size > 32 || parts.any {
                it.isBlank() || it == "." || it == ".." || it.endsWith('.') || it != it.trim() ||
                    it.toByteArray().size > 255 || it.equals(".git", true)
            } || path.any { it == '\\' || it == ':' || it.isISOControl() || it in '\u202A'..'\u202E' || it in '\u2066'..'\u2069' }
        ) reject("仓库含不安全或过长的文件路径")
    }

    private data class Entry(val name: String, val size: Int, val packed: Int, val crc: Long)

    // ZipInputStream alone accepts a download truncated just before the central directory.
    // Require a single disk, contiguous local records, and a matching GitHub ZIP32 index.
    private fun index(zip: ByteArray): List<Entry> {
        val data = ByteBuffer.wrap(zip).order(ByteOrder.LITTLE_ENDIAN)
        fun short(at: Int) = data.getShort(at).toInt() and 0xffff
        fun int(at: Int) = data.getInt(at)
        fun valid(ok: Boolean) { if (!ok) reject(BROKEN) }
        // Codeload includes a commit id as the ZIP comment.
        val end = (zip.size - 22 downTo maxOf(0, zip.size - 22 - 65535)).firstOrNull {
            int(it) == 0x06054b50 && it + 22 + short(it + 20) == zip.size
        } ?: reject(BROKEN)
        val count = short(end + 10)
        if (count > 5000) reject("仓库条目超过 5000 个")
        var at = int(end + 16)
        valid(int(end + 4) == 0 && short(end + 8) == count && at in 0..end && int(end + 12) == end - at)
        val start = at
        var local = 0
        var total = 0
        val entries = ArrayList<Entry>(count)
        repeat(count) {
            valid(at + 46 <= end && int(at) == 0x02014b50 && short(at + 34) == 0)
            val flags = short(at + 8)
            val method = short(at + 10)
            val crc = int(at + 16)
            val packed = int(at + 20)
            val size = int(at + 24)
            val length = short(at + 28)
            val next = at + 46 + length + short(at + 30) + short(at + 32)
            valid(next <= end && length in 1..1024 && (flags and 0x080e.inv()) == 0)
            valid(method == 8 || (method == 0 && size == packed && (flags and 8) == 0))
            valid(packed in 0..start && size >= 0 && (size != 0 || crc == 0))
            val name = Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(zip, at + 46, length)).toString()
            checkPath(name.removeSuffix("/"))
            val kind = short(at + 40) and 0xf000
            val dir = name.endsWith('/')
            if (kind != 0 && kind != (if (dir) 0x4000 else 0x8000)) reject("仓库含符号链接或特殊文件")
            valid(!dir || size == 0)
            if (size > MAX_FILE) reject("仓库单文件超过 8 MiB")
            if (name.endsWith("/SKILL.md") && size > MAX_MD) reject("SKILL.md 超过 256 KiB")
            total += size
            if (total > MAX_TOTAL) reject("仓库解压后超过 32 MiB")

            valid(int(at + 42) == local && local + 30 <= start && int(local) == 0x04034b50)
            valid(short(local + 6) == flags && short(local + 8) == method && short(local + 26) == length)
            val after = local + 30 + length + short(local + 28) + packed
            valid(after <= start)
            valid(ByteBuffer.wrap(zip, local + 30, length) == ByteBuffer.wrap(zip, at + 46, length))
            if (flags and 8 != 0) {
                // Streaming writers (including JDK ZipOutputStream) put sizes after the data.
                valid(after + 12 <= start)
                val desc = if (int(after) == 0x08074b50) after + 4 else after
                valid(desc + 12 <= start && int(desc) == crc && int(desc + 4) == packed && int(desc + 8) == size)
                local = desc + 12
            } else {
                valid(int(local + 14) == crc && int(local + 18) == packed && int(local + 22) == size)
                local = after
            }
            entries += Entry(name, size, packed, crc.toLong() and 0xffffffffL)
            at = next
        }
        valid(local == start && at == end)
        return entries
    }

    private fun readSnapshot(repo: String, zip: ByteArray): List<SkillListing> {
        val entries = index(zip)
        val root = (entries.firstOrNull()?.name ?: reject("仓库为空")).substringBefore('/') + "/"
        val seen = sortedSetOf<String>()
        val prefixes = mutableListOf<String>()
        for (entry in entries) {
            if (!entry.name.startsWith(root)) reject("仓库快照必须只有一个根目录")
            val key = canonical(entry.name)
            if (!seen.add(key)) reject("仓库含重复路径或大小写冲突")
            if (entry.name.endsWith("/SKILL.md")) prefixes += entry.name.removeSuffix("SKILL.md")
        }
        if (prefixes.isEmpty()) reject("未在仓库中找到 SKILL.md")
        if (prefixes.size > 512) reject("仓库技能超过 512 个")
        val files = sortedMapOf<String, ByteArray>()
        ZipInputStream(ByteArrayInputStream(zip)).use { stream ->
            for (expected in entries) {
                val item = stream.nextEntry ?: reject(BROKEN)
                if (item.name != expected.name) reject(BROKEN)
                val bytes = ByteArray(expected.size)
                var offset = 0
                while (offset < bytes.size) {
                    val n = stream.read(bytes, offset, bytes.size - offset)
                    if (n <= 0) reject(BROKEN)
                    offset += n
                }
                // Verify EOF/CRC, including empty files. Never drain an oversized entry.
                if (stream.read() != -1 || item.size != bytes.size.toLong() ||
                    item.compressedSize != expected.packed.toLong() || item.crc != expected.crc
                ) reject(BROKEN)
                if (!item.isDirectory) {
                    val prefix = canonical(item.name) + "/"
                    if (seen.tailSet(prefix).firstOrNull()?.startsWith(prefix) == true) {
                        reject("仓库文件与目录路径冲突")
                    }
                    files[item.name] = bytes
                }
            }
        }
        var references = 0
        return prefixes.map { prefix ->
            val path = prefix.removePrefix(root).removeSuffix("/")
            val manifest = files.getValue(prefix + "SKILL.md")
            val text = Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(manifest)).toString()
            val fallback = path.substringAfterLast('/').ifEmpty { repo.substringAfter('/') }
            val parsed = SkillRepository.parseSkillMd(text)
            val plain = text.removePrefix("\uFEFF").trimStart()
            if (parsed == null && (plain.isBlank() || plain.startsWith("---"))) {
                reject("${path.ifEmpty { repo }} 的 SKILL.md 为空或格式错误")
            }
            // Installation compares this verbatim with parseSkillMd (even quoted names).
            val name = parsed?.name ?: fallback
            if (name.length > 255 || name.any { it.isISOControl() || it in '\u202A'..'\u202E' || it in '\u2066'..'\u2069' }) {
                reject("技能名称过长或含不安全字符")
            }
            val folder = linkedMapOf<String, ByteArray>()
            for ((file, bytes) in files.tailMap(prefix)) {
                if (!file.startsWith(prefix)) break
                if (++references > 12000) reject("仓库嵌套的技能文件过多")
                folder[file.removePrefix(prefix)] = bytes
            }
            SkillListing(repo, path, name, display(parsed?.description.orEmpty(), 2048), folder)
        }.sortedWith(compareBy({ it.name.lowercase() }, { it.path }))
    }

    private fun canonical(path: String) =
        Normalizer.normalize(path.removeSuffix("/"), Normalizer.Form.NFC).lowercase()

    private fun display(value: String, max: Int) = value.trim().removeSurrounding("\"").removeSurrounding("'")
        .take(max).filterNot { it in '\u202A'..'\u202E' || it in '\u2066'..'\u2069' || it.isISOControl() && it != '\n' }
}
