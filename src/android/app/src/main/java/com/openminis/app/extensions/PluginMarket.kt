package com.openminis.app.extensions

import okhttp3.Authenticator
import okhttp3.CookieJar
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

internal data class PluginListing(
    val repo: String,
    val path: String,
    val id: String,
    val description: String,
    val version: String,
    val servers: Map<String, String>,
)

/** Blocking, metadata only. Never resolve, probe or follow a discovered server URL. */
internal class PluginMarket(private val client: OkHttpClient) {
    companion object {
        const val OFFICIAL = "anthropics/claude-plugins-official"
        const val REGISTRY = "mcp-registry"
        private const val INDEX = ".claude-plugin/marketplace.json"
        private val repoName = Regex("[A-Za-z0-9](?:[A-Za-z0-9-]{0,37}[A-Za-z0-9])?/[A-Za-z0-9_.-]{1,100}")
        private val segment = Regex("[A-Za-z0-9_.-]{1,80}")
        private val name = Regex("[a-z0-9][a-z0-9-]{0,47}")
        private val versionCode = Regex("[A-Za-z0-9][A-Za-z0-9.+_-]{0,63}")
        private val label = Regex("[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?")
        private val tld = Regex("[a-z]{2,63}")
        private val rawName = Regex("[A-Za-z0-9_-]{1,48}")
        private val endpoint = Regex("https://[a-zA-Z0-9.-]+(?::443)?(?:/[a-zA-Z0-9_./~-]*)?")
        private const val CONTEXT7 = "https://mcp.context7.com/mcp?client=claude-code-plugin"
        private val blocked = setOf(
            "localhost", "local", "lan", "home", "internal", "localdomain", "arpa", "onion",
            "nip.io", "sslip.io", "localtest.me", "lvh.me", "ts.net",
            // These bare URLs still require OAuth or a token.
            "gitlab.com", "mcp.linear.app", "mcp.asana.com", "api.githubcopilot.com",
        )
        private val curated = listOf(
            Triple("microsoft-learn", "com.microsoft/microsoft-learn-mcp", "https://learn.microsoft.com/api/mcp"),
            Triple("cloudflare-docs", "com.cloudflare.mcp/mcp", "https://docs.mcp.cloudflare.com/mcp"),
            Triple("wikipedia", "io.github.cyanheads/wikipedia-mcp-server", "https://wikipedia.caseyjhand.com/mcp"),
            Triple("arxiv", "io.github.cyanheads/arxiv-mcp-server", "https://arxiv.caseyjhand.com/mcp"),
        )
    }

    fun browse(repo: String): List<PluginListing> {
        // Keep the caller's route (including proxy CONNECT), not its HTTP credentials.
        val http = client.newBuilder().apply {
            interceptors().clear()
            networkInterceptors().clear()
        }.authenticator(Authenticator.NONE).cookieJar(CookieJar.NO_COOKIES).cache(null)
            .followRedirects(false).followSslRedirects(false).retryOnConnectionFailure(false)
            .callTimeout(10, TimeUnit.SECONDS).build()
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30)
        return readMarket(repo) { url, limit ->
            val left = deadline - System.nanoTime()
            if (left <= 0) throw IOException("插件源加载超时")
            val call = http.newCall(Request.Builder().url(url).build())
            call.timeout().timeout(minOf(left, TimeUnit.SECONDS.toNanos(10)), TimeUnit.NANOSECONDS)
            try {
                call.execute().use { response ->
                    if (response.code == 404) return@readMarket null
                    if (response.code != 200) throw MarketError("插件源请求失败：HTTP ${response.code}（不跟随重定向）")
                    val body = response.body ?: throw MarketError("插件源响应为空")
                    val source = body.source()
                    if (body.contentLength() > limit || source.request(limit + 1L)) {
                        throw MarketError("插件源文件过大（上限 ${limit / 1024} KiB）")
                    }
                    source.readUtf8()
                }
            } catch (e: MarketError) {
                throw e
            } catch (e: IOException) {
                throw IOException("插件源下载失败，请检查网络或稍后重试", e)
            }
        }
    }

    private class MarketError(message: String) : IOException(message)

    internal fun readMarket(input: String, get: (String, Int) -> String?): List<PluginListing> {
        val repo = input.trim()
        var failure: IOException? = null
        fun fetch(url: String, limit: Int = 65536): JSONObject? = try {
            get(url, limit)?.let { parse(it) }
        } catch (e: IOException) {
            failure = e
            null
        }
        val result = if (repo == REGISTRY) {
            curated.mapNotNull { (id, key, expected) ->
                val url = "https://registry.modelcontextprotocol.io/v0.1/servers/${key.replace("/", "%2F")}/versions/latest"
                val doc = fetch(url) ?: return@mapNotNull null
                val info = doc.optJSONObject("_meta")?.optJSONObject("io.modelcontextprotocol.registry/official")
                    ?: return@mapNotNull null
                val server = doc.optJSONObject("server") ?: return@mapNotNull null
                if (info.opt("status") != "active" || info.opt("isLatest") != true || server.opt("name") != key) {
                    return@mapNotNull null
                }
                val remotes = server.optJSONArray("remotes") ?: return@mapNotNull null
                val matched = (0 until remotes.length()).any { i ->
                    val remote = remotes.optJSONObject(i) ?: return@any false
                    remote.opt("type") == "streamable-http" && remote.length() == 2 && remote.opt("url") == expected
                }
                if (matched) listing(repo, key, id, server, mapOf(id to expected)) else null
            }
        } else {
            require(repoName.matches(repo) && repo.substringAfter('/') !in setOf(".", "..")) {
                "插件源须为公开 GitHub 仓库 owner/repo 或 $REGISTRY"
            }
            val base = "https://raw.githubusercontent.com/$repo/HEAD"
            val text = get("$base/$INDEX", 512 * 1024) ?: throw MarketError("仓库不存在或缺少 $INDEX")
            val plugins = parse(text).optJSONArray("plugins") ?: throw MarketError("市场清单缺少 plugins 数组")
            val seen = mutableSetOf<String>()
            val candidates = (0 until plugins.length()).asSequence().mapNotNull { i ->
                val entry = plugins.optJSONObject(i) ?: return@mapNotNull null
                val id = safeName(entry.opt("name")) ?: return@mapNotNull null
                val path = (entry.opt("source") as? String)?.removePrefix("./")?.removeSuffix("/")
                    ?: return@mapNotNull null
                if (path.length > 200 || path.split('/').any { !segment.matches(it) || it == "." || it == ".." }) {
                    return@mapNotNull null
                }
                if (repo.equals(OFFICIAL, true) && !path.startsWith("external_plugins/")) return@mapNotNull null
                if (!seen.add(id)) return@mapNotNull null
                Triple(id, path, entry)
            }.distinctBy { it.second }.take(32)
            candidates.mapNotNull { (id, path, entry) ->
                val config = fetch("$base/$path/.mcp.json") ?: return@mapNotNull null
                val servers = parseServers(config)
                if (servers.isEmpty()) return@mapNotNull null
                listing(repo, path, id, entry, servers)
            }.toList()
        }
        if (result.isEmpty()) throw failure ?: MarketError("未找到兼容插件：仅提供免密配置的远程 HTTPS MCP 组件，不安装脚本、hooks 或 stdio")
        return result
    }

    private fun safeName(raw: Any?): String? {
        if (raw !is String || !rawName.matches(raw)) return null
        return raw.lowercase().replace('_', '-').takeIf { name.matches(it) }
    }

    private fun parseServers(config: JSONObject): Map<String, String> {
        val items = if (config.has("mcpServers")) config.optJSONObject("mcpServers") ?: return emptyMap() else config
        val servers = sortedMapOf<String, String>()
        for (key in items.keys()) {
            val id = safeName(key) ?: continue
            val item = items.optJSONObject(key) ?: continue
            // Positive field list excludes command, args, env, headers, oauth, etc., even if a URL exists.
            if (item.keys().asSequence().any { it != "type" && it != "url" }) continue
            if (item.has("type")) {
                when (item.opt("type")) {
                    "http", "streamable-http", "sse" -> Unit
                    else -> continue
                }
            }
            val raw = item.opt("url") as? String ?: continue
            if (raw.length > 512 || (raw != CONTEXT7 && !endpoint.matches(raw))) continue
            val host = raw.toHttpUrlOrNull()?.host ?: continue
            val labels = host.split('.')
            if (labels.size < 2 || host.length > 253 || !tld.matches(labels.last()) || !labels.all { label.matches(it) }) continue
            if (blocked.any { host == it || host.endsWith(".$it") }) continue
            if (raw.split('/').any { it == "." || it == ".." }) continue
            if (servers.containsKey(id) || servers.size >= 12) return emptyMap()
            servers[id] = raw
        }
        return servers.toMap()
    }

    private fun listing(repo: String, path: String, id: String, meta: JSONObject, servers: Map<String, String>): PluginListing {
        val description = (meta.opt("description") as? String).orEmpty().take(500)
            .replace(Regex("[\\p{Cc}\\p{Cf}]+"), " ").trim()
        val version = (meta.opt("version") as? String)?.takeIf { versionCode.matches(it) } ?: run {
            val canonical = servers.entries.joinToString("\n") { "${it.key}=${it.value}" }
            val digest = MessageDigest.getInstance("SHA-256").digest(canonical.toByteArray())
            digest.take(8).joinToString("", prefix = "sha256-") { "%02x".format(it) }
        }
        return PluginListing(repo, path, id, "仅 HTTPS MCP 组件 · ${description.ifEmpty { id }}", version, servers)
    }

    // Android's recursive JSONTokener does not limit nesting. Bound it before parsing.
    private fun parse(text: String): JSONObject {
        var depth = 0
        var quoted = false
        var escape = false
        for (c in text) {
            when {
                escape -> escape = false
                quoted && c == '\\' -> escape = true
                c == '"' -> quoted = !quoted
                quoted -> Unit
                c == '{' || c == '[' -> if (++depth > 32) throw MarketError("插件源 JSON 嵌套过深")
                c == '}' || c == ']' -> depth--
                c == '/' || c == '#' || c == '\'' -> throw MarketError("插件源 JSON 格式错误")
            }
        }
        if (quoted || depth != 0) throw MarketError("插件源 JSON 不完整")
        return try {
            JSONObject(text)
        } catch (_: org.json.JSONException) {
            throw MarketError("插件源 JSON 格式错误")
        }
    }
}
