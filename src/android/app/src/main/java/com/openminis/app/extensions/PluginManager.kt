package com.openminis.app.extensions

import com.openminis.app.data.repository.MCPRepository.MCPServerConfig as Server
import org.json.JSONObject
import java.security.MessageDigest

/** Only the disclosed remote tools are registered; no manifest text becomes system instructions. */
internal data class InstalledPlugin(val item: PluginListing, val members: List<Server>) {
    val active get() = members.all { it.enabled }
    fun matches(other: PluginListing) = item.repo == other.repo && item.path == other.path && item.id == other.id
}

internal object PluginManager {
    private fun key(item: PluginListing, name: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest("${item.repo}/${item.path}:${item.id}:$name".toByteArray())
        return "plug-${item.id.take(25)}-" + digest.take(8).joinToString("") { "%02x".format(it) }
    }

    fun installed(list: List<Server>): List<InstalledPlugin> = list.filter { it.market != null }
        .groupBy { it.market!! }.mapNotNull { (receipt, members) ->
            runCatching {
                val json = JSONObject(receipt)
                val pairs = json.getJSONObject("servers")
                val item = PluginListing(json.getString("repo"), json.getString("path"), json.getString("id"),
                    "HTTPS MCP", json.getString("version"), pairs.keys().asSequence().associateWith { pairs.getString(it) })
                val valid = members.filter { member -> item.servers.any { (name, url) ->
                    key(item, name) == member.id && url == member.url && !member.isStdio && member.oauth == null && member.headers.isEmpty()
                } }
                if (valid.isEmpty()) null else InstalledPlugin(item, valid)
            }.getOrNull()
        }

    fun changes(next: PluginListing?, old: InstalledPlugin?, enabled: Boolean? = null): List<Server> {
        if (next == null) return emptyList()
        require(old == null || old.matches(next)) { "不能从不同来源更新插件" }
        val receipt = JSONObject().put("repo", next.repo).put("path", next.path).put("id", next.id)
            .put("version", next.version).put("servers", JSONObject(next.servers)).toString()
        return next.servers.map { (name, url) ->
            val id = key(next, name)
            val previous = old?.members?.find { it.id == id }
            Server(id = id, url = url, note = "${next.id} / $name · ${java.net.URI(url).host}",
                enabled = enabled ?: previous?.enabled ?: old?.active ?: true,
                createdAt = previous?.createdAt ?: System.currentTimeMillis(), market = receipt)
        }
    }
}
