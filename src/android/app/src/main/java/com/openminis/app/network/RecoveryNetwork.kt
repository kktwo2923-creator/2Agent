package com.openminis.app.network

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import kotlinx.coroutines.flow.MutableStateFlow
import java.io.Closeable

/** Identity and path attributes are never logged. null means unknown, not offline. */
internal class RecoveryNetwork : Closeable {
    data class State(val online: Boolean?, val generation: Long)
    val state = MutableStateFlow(State(null, 0L))
    private var identity: Any? = null
    private var blocked = false
    private var links: Any? = null
    private var transports: Any? = null
    private var unregister: (() -> Unit)? = null

    private fun publish(online: Boolean) {
        state.value = State(online, state.value.generation + 1)
    }
    @Synchronized fun default(id: Any?) {
        if (state.value.online != null && identity == id) return
        identity = id
        blocked = false
        links = null
        transports = null
        publish(id != null)
    }
    // Android may retain the same default network while temporarily withholding UID access.
    // A blocked path is not a new network and must not be promoted by a link notification.
    @Synchronized fun blocked(id: Any, value: Boolean) {
        if (identity != id || blocked == value) return
        blocked = value
        publish(!blocked)
    }
    @Synchronized fun lost(id: Any) { if (identity == id) default(null) }
    @Synchronized fun properties(id: Any, next: Any, isLink: Boolean) {
        if (identity != id) return
        val previous = if (isLink) links else transports
        if (isLink) links = next else transports = next
        // Initial attribute notifications belong to onAvailable, not a second path.
        if (previous != null && previous != next) publish(!blocked)
    }

    fun open(context: Context?): RecoveryNetwork {
        if (context == null) return this
        try {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return this
            val callback = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) = default(network)
                override fun onLost(network: Network) = lost(network)
                override fun onBlockedStatusChanged(network: Network, blocked: Boolean) =
                    this@RecoveryNetwork.blocked(network, blocked)
                override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
                    properties(network, (0..5).filter { caps.hasTransport(it) }, false)
                }
                override fun onLinkPropertiesChanged(network: Network, lp: LinkProperties) {
                    properties(network, listOf(lp.interfaceName, lp.dnsServers, lp.routes.toSet(), lp.httpProxy, lp.linkAddresses.toSet()), true)
                }
            }
            cm.registerDefaultNetworkCallback(callback)
            unregister = { cm.unregisterNetworkCallback(callback) }
            val initial = cm.activeNetwork
            synchronized(this) { if (state.value.online == null) default(initial) }
        } catch (_: RuntimeException) {
            // No permission/callback quota: no offline assertion and no alternate route.
        }
        return this
    }
    override fun close() {
        runCatching { unregister?.invoke() }
        unregister = null
    }
}
