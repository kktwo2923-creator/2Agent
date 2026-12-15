package com.openminis.app.extensions

import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

/** Fixtures only. Never contact a repository or an MCP endpoint from a unit test. */
class PluginMarketTest {
    private val market = PluginMarket(OkHttpClient())
    private val root = "https://raw.githubusercontent.com/team/tools/HEAD/"
    private val good = """{"url":"https://docs.example.org/mcp"}"""
    private val index = """{"plugins":[{"name":"Doc_Set","source":"./tools/docs/","description":"文档"}]}"""
    private fun browse(json: String) = market.readMarket("team/tools") { url, _ ->
        when (url) {
            root + ".claude-plugin/marketplace.json" -> index
            root + "tools/docs/.mcp.json" -> json
            else -> error("Unexpected URL: $url")
        }
    }.single()

    @Test fun context7OfficialFixture() {
        val listing = market.readMarket(PluginMarket.OFFICIAL) { url, _ ->
            when (url.removePrefix("https://raw.githubusercontent.com/anthropics/claude-plugins-official/HEAD/")) {
                ".claude-plugin/marketplace.json" -> """{"plugins":[
                    {"name":"skip","source":{"source":"url","url":"https://elsewhere.org"}},
                    {"name":"context7","source":"./external_plugins/context7"}]}"""
                "external_plugins/context7/.mcp.json" -> """{"mcpServers":{"context7":{
                    "type":"http","url":"https://mcp.context7.com/mcp?client=claude-code-plugin"}}}"""
                else -> error("Unexpected URL: $url")
            }
        }.single()
        assertEquals("external_plugins/context7", listing.path)
        assertEquals("sha256-b5fbb9f347267944", listing.version)
        assertEquals("https://mcp.context7.com/mcp?client=claude-code-plugin", listing.servers["context7"])
    }

    @Test fun onlyExtractAnonymousComponentsAndStableDigest() {
        val second = """{"type":"http","url":"https://two.example.org/mcp"}"""
        val listing = browse("""{"mcpServers":{
            "One":$good,"two":$second,"stdio":{"command":"node"},
            "auth":{"url":"https://three.example.org","headers":{"Authorization":"Bearer token"}},
            "run":{"url":"https://four.example.org","command":"sh"},
            "oauth":{"url":"https://five.example.org","oauth":{}},
            "env":{"url":"https://six.example.org","env":{}},
            "bad name":$good},"hooks":{"command":"ignored"}}""")
        assertEquals("doc-set", listing.id)
        assertTrue(listing.description.contains("文档"))
        assertEquals(setOf("one", "two"), listing.servers.keys)
        assertEquals(listing.version, browse("""{"two":$second,"one":$good}""").version)
        assertTrue(listing.version != browse("""{"one":$good}""").version)
    }

    @Test fun rejectCredentialsTemplatesNonPublicHostsAndUnsupportedTransports() {
        for (url in listOf("http://docs.example.org", "https://127.0.0.1", "https://[::1]", "https://localhost",
            "https://x.local", "https://192.168.1.1.nip.io", "https://a.example.org:8080", "https://a@foo.org",
            "https://foo.org/?token=abc", "https://foo.org/${'$'}{SECRET}", "https://foo.org/%24%7BKEY%7D",
            "https://foo.org/../x", "https://mcp.linear.app/mcp", "https://gitlab.com/api/v4/mcp")) {
            assertThrows(url, IOException::class.java) { browse("""{"bad":{"url":"$url"}}""") }
        }
        assertThrows(IOException::class.java) { browse("""{"x":{"type":"stdio","url":"https://foo.org"}}""") }
        assertThrows(IOException::class.java) { browse("""{"A":$good,"a":$good}""") }
    }

    @Test fun rejectTraversalAndBoundRequests() {
        for (repo in listOf("../x", "team/..", "a/b/c", "https://github.com/team/repo", "a/b?x", "a/b#x")) {
            assertThrows(IllegalArgumentException::class.java) { market.readMarket(repo) { _, _ -> error("network") } }
        }
        val paths = listOf("./../x", "//other.org", "./a//b", "./%2e%2e", "./a?key", "https://other.org") +
            (0..99).map { "./dir$it" }
        val entries = paths.mapIndexed { n, path -> """{"name":"p$n","source":"$path","version":"v1.2"}""" }
        var calls = 0
        val rows = market.readMarket("team/tools") { url, limit ->
            if (url == root + ".claude-plugin/marketplace.json") {
                assertEquals(524288, limit)
                """{"plugins":[${entries.joinToString(",")}]}"""
            } else {
                assertEquals(root + "dir${calls++}/.mcp.json", url)
                assertEquals(65536, limit)
                if (calls == 1) null else """{"docs":$good}"""
            }
        }
        assertEquals(32, calls)
        assertEquals(31, rows.size)
        assertEquals("v1.2", rows.first().version)
    }

    @Test fun invalidOrDeeplyNestedDocumentsFailClosed() {
        for (doc in listOf("<html>", "{}", "[".repeat(1000) + "]".repeat(1000))) {
            assertThrows(IOException::class.java) { market.readMarket("org/repo") { _, _ -> doc } }
        }
    }

    @Test fun registryPinsPublisherStatusAndExactRemote() {
        val url = "https://learn.microsoft.com/api/mcp"
        val doc = """{"server":{"name":"com.microsoft/microsoft-learn-mcp","version":"1.0.0",
          "remotes":[{"type":"streamable-http","url":"$url"}]},
          "_meta":{"io.modelcontextprotocol.registry/official":{"status":"active","isLatest":true}}}"""
        fun registry(body: String) = market.readMarket(PluginMarket.REGISTRY) { request, _ ->
            assertTrue(request.startsWith("https://registry.modelcontextprotocol.io/v0.1/servers/"))
            if (request.endsWith("/com.microsoft%2Fmicrosoft-learn-mcp/versions/latest")) body else null
        }
        assertEquals(mapOf("microsoft-learn" to url), registry(doc).single().servers)
        for (bad in listOf(doc.replace("active", "deleted"), doc.replace("true", "false"),
            doc.replace(url, "https://other.org"), doc.replace("com.microsoft/", "other/"),
            doc.replace("\"url\"", "\"headers\":[],\"url\""))) {
            assertThrows(IOException::class.java) { registry(bad) }
        }
    }
}
