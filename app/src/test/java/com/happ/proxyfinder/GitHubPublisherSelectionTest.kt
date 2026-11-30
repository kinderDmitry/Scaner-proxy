package com.happ.proxyfinder

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class GitHubPublisherSelectionTest {
    private fun item(id: String, protocol: String, verified: Boolean = true): ProxyItem {
        val host = "$id.example"
        val uuid = "11111111-1111-4111-8111-111111111111"
        val raw = when (protocol) {
            "VLESS" -> "vless://$uuid@$host:443?security=tls"
            "SOCKS5" -> "socks5://$host:443"
            "VMESS" -> {
                val json = """{"add":"$host","port":"443","id":"$uuid","aid":"0","scy":"auto","net":"ws","tls":"tls","path":"/ws","host":"cdn.example"}"""
                val encoded = java.util.Base64.getEncoder().withoutPadding()
                    .encodeToString(json.toByteArray(Charsets.UTF_8))
                "vmess://$encoded"
            }
            "TROJAN" -> "trojan://secret@$host:443?sni=cdn.example"
            "SHADOWSOCKS" -> {
                val credentials = java.util.Base64.getEncoder().withoutPadding()
                    .encodeToString("aes-128-gcm:secret".toByteArray(Charsets.UTF_8))
                "ss://$credentials@$host:8388"
            }
            "HYSTERIA2" -> "hysteria2://secret@$host:443?sni=cdn.example"
            else -> error("Unsupported test protocol: $protocol")
        }
        val port = if (protocol == "SHADOWSOCKS") 8388 else 443
        return ProxyItem(
            id = id, host = host, port = port, protocol = protocol,
            source = "test", rawConfig = raw,
            checkStatus = if (verified) "Проверен через sing-box · HTTP 204" else "TCP доступен",
            latencyMs = if (verified) 35 else null, checkedAt = 1800000000000L
        )
    }

    @Test
    fun selectsVerifiedSupportedProtocolsAndAppliesLimit() {
        val result = selectVerifiedForPublication(listOf(
            item("vless-1", "VLESS"), item("socks-1", "SOCKS5"),
            item("vless-2", "VLESS"), item("vmess-1", "VMESS"),
            item("unverified", "VLESS", false)
        ), 3)
        assertEquals(3, result.size)
        assertEquals(listOf("vless-1", "socks-1", "vless-2"), result.map { it.id })
    }

    @Test
    fun includesValidVmessNodesInPublicationSelection() {
        val vmess = item("vmess", "VMESS")
        assertEquals(listOf("vmess"), selectVerifiedForPublication(listOf(vmess), 5).map { it.id })
    }

    @Test
    fun selectsAllSixProtocolsSupportedByHapp() {
        val supported = listOf("VLESS", "VMESS", "TROJAN", "SHADOWSOCKS", "SOCKS5", "HYSTERIA2")
            .mapIndexed { index, protocol -> item("supported-$index", protocol) }
        val selected = selectVerifiedForPublication(supported, 10)
        assertEquals(6, selected.size)
        assertEquals(
            setOf("VLESS", "VMESS", "TROJAN", "SHADOWSOCKS", "SOCKS5", "HYSTERIA2"),
            selected.map { it.protocol }.toSet()
        )
    }

    @Test
    fun rejectsLimitsOutsideOneToFiveHundred() {
        assertThrows(IllegalArgumentException::class.java) { selectVerifiedForPublication(emptyList(), 0) }
        assertThrows(IllegalArgumentException::class.java) { selectVerifiedForPublication(emptyList(), 501) }
    }
}
