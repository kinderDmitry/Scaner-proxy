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

    @Test fun onlyVerifiedVlessNodesAreSelectedAndLimitIsApplied() {
        val result = selectVlessForPublication(listOf(
            item("vless-1", "VLESS"), item("socks-1", "SOCKS5"),
            item("vless-2", "VLESS"), item("unverified", "VLESS", false)
        ), 1)
        assertEquals(1, result.size)
        assertEquals("vless-1", result.single().id)
    }

    @Test fun rejectsLimitsOutsideOneToFiveHundred() {
        assertThrows(IllegalArgumentException::class.java) { selectVlessForPublication(emptyList(), 0) }
        assertThrows(IllegalArgumentException::class.java) { selectVlessForPublication(emptyList(), 501) }
    }
}
