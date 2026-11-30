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

    @Test fun rejectsLimitsOutsideOneToFiveHundred() {
        assertThrows(IllegalArgumentException::class.java) { selectVlessForPublication(emptyList(), 0) }
        assertThrows(IllegalArgumentException::class.java) { selectVlessForPublication(emptyList(), 501) }
    }
}
