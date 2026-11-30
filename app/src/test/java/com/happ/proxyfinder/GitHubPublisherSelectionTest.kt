package com.happ.proxyfinder

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class GitHubPublisherSelectionTest {
    private fun item(id: String, protocol: String, verified: Boolean = true) = ProxyItem(
        id = id, host = id + ".example", port = 443, protocol = protocol,
        source = "test", rawConfig = protocol.lowercase() + "://" + id + ".example:443",
        checkStatus = if (verified) "Проверен через generate_204" else "TCP доступен",
        latencyMs = if (verified) 35 else null, checkedAt = 1800000000000L
    )

    @Test fun selectsVerifiedSupportedProtocolsAndAppliesLimit() {
        val result = selectVerifiedForPublication(listOf(
            item("vless-1", "VLESS"), item("socks-1", "SOCKS5"),
            item("vless-2", "VLESS"), item("vmess-1", "VMESS"),
            item("unverified", "VLESS", false)
        ), 3)
        assertEquals(3, result.size)
        assertEquals(listOf("vless-1", "socks-1", "vless-2"), result.map { it.id })
    }

    @Test fun includesValidVmessNodesInPublicationSelection() {
        val vmessJson = """{"add":"vmess.example","port":"443","id":"11111111-1111-4111-8111-111111111111","aid":"0","scy":"auto","net":"ws","tls":"tls","sni":"cdn.example","path":"/ws","host":"cdn.example"}"""
        val encoded = java.util.Base64.getEncoder().withoutPadding().encodeToString(vmessJson.toByteArray())
        val vmess = ProxyItem(
            id = "vmess", host = "vmess.example", port = 443, protocol = "VMESS",
            source = "test", rawConfig = "vmess://$encoded",
            checkStatus = "Проверен через sing-box · HTTP 204", latencyMs = 35, checkedAt = 1800000000000L
        )
        assertEquals(listOf("vmess"), selectVerifiedForPublication(listOf(vmess), 5).map { it.id })
    }

    @Test fun rejectsLimitsOutsideOneToFiveHundred() {
        assertThrows(IllegalArgumentException::class.java) { selectVerifiedForPublication(emptyList(), 0) }
        assertThrows(IllegalArgumentException::class.java) { selectVlessForPublication(emptyList(), 501) }
    }
}
