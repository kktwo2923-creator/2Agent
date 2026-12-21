package com.openminis.app.channels

import android.content.Context
import java.net.URI
import java.util.UUID

data class ChannelGatewayConfig(
    val baseUrl: String = "",
    val deviceId: String = "",
    val token: String = "",
    val enabled: Boolean = false,
) {
    val ready: Boolean get() = enabled && baseUrl.isNotBlank() && token.isNotBlank()

    companion object {
        /** Returns a normalized base URL, or null when it is not a plain HTTP(S) endpoint. */
        fun normalizeBaseUrl(raw: String): String? {
            val value = raw.trim().trimEnd('/')
            if (value.isEmpty() || value.length > 400) return null
            val uri = runCatching { URI(value) }.getOrNull() ?: return null
            if (uri.scheme != "https" && uri.scheme != "http") return null
            if (uri.host.isNullOrBlank() || uri.userInfo != null || uri.query != null || uri.fragment != null) return null
            return value
        }
    }
}

object ChannelConfig {
    private const val PREFS = "channel_gateway_v1"
    private const val KEY_URL = "base_url"
    private const val KEY_TOKEN = "device_token"
    private const val KEY_DEVICE = "device_id"
    private const val KEY_ENABLED = "enabled"

    fun load(context: Context): ChannelGatewayConfig {
        val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        var deviceId = prefs.getString(KEY_DEVICE, null).orEmpty()
        if (deviceId.isBlank()) {
            deviceId = UUID.randomUUID().toString()
            prefs.edit().putString(KEY_DEVICE, deviceId).apply()
        }
        return ChannelGatewayConfig(
            baseUrl = prefs.getString(KEY_URL, "").orEmpty(),
            deviceId = deviceId,
            token = prefs.getString(KEY_TOKEN, "").orEmpty(),
            enabled = prefs.getBoolean(KEY_ENABLED, false),
        )
    }

    fun save(context: Context, config: ChannelGatewayConfig) {
        val normalized = ChannelGatewayConfig.normalizeBaseUrl(config.baseUrl) ?: error("网关地址必须是 HTTP(S) URL")
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(KEY_URL, normalized)
            .putString(KEY_TOKEN, config.token.trim())
            .putString(KEY_DEVICE, config.deviceId.ifBlank { UUID.randomUUID().toString() })
            .putBoolean(KEY_ENABLED, config.enabled)
            .apply()
    }
}
