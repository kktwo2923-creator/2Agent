package com.openminis.app.channels

import org.junit.Assert.*
import org.junit.Test

class ChannelConfigTest {
    @Test fun normalizesHttpAndHttpsGatewayUrls() {
        assertEquals("https://gateway.example.com", ChannelGatewayConfig.normalizeBaseUrl(" https://gateway.example.com/ "))
        assertEquals("http://127.0.0.1:8787", ChannelGatewayConfig.normalizeBaseUrl("http://127.0.0.1:8787///"))
        assertEquals("https://gateway.example.com/base", ChannelGatewayConfig.normalizeBaseUrl("https://gateway.example.com/base"))
    }

    @Test fun rejectsCredentialsQueriesAndOtherSchemes() {
        assertNull(ChannelGatewayConfig.normalizeBaseUrl(""))
        assertNull(ChannelGatewayConfig.normalizeBaseUrl("ftp://gateway.example.com"))
        assertNull(ChannelGatewayConfig.normalizeBaseUrl("https://user:pass@gateway.example.com"))
        assertNull(ChannelGatewayConfig.normalizeBaseUrl("https://gateway.example.com?token=x"))
        assertNull(ChannelGatewayConfig.normalizeBaseUrl("https://gateway.example.com#fragment"))
    }

    @Test fun readyRequiresEnabledUrlAndToken() {
        assertFalse(ChannelGatewayConfig().ready)
        assertFalse(ChannelGatewayConfig(baseUrl = "https://x", token = "t", enabled = false).ready)
        assertTrue(ChannelGatewayConfig(baseUrl = "https://x", token = "t", enabled = true).ready)
    }
}
