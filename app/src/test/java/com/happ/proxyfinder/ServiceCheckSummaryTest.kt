package com.happ.proxyfinder

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ServiceCheckSummaryTest {
    @Test
    fun reportsAccessibleBlockedAndUnavailableServicesSeparately() {
        val summary = formatServiceCheckSummary(
            mapOf("YouTube" to 204, "Instagram" to 403, "Telegram Web" to null)
        )
        assertTrue(summary.contains("YouTube ✓"))
        assertTrue(summary.contains("Instagram ✗ HTTP 403"))
        assertTrue(summary.contains("Telegram Web ❗ нет ответа"))
        assertTrue(!summary.contains("ChatGPT"))
    }

    @Test
    fun telegramUnauthorizedApiResponseIsNotReportedAsWorking() {
        val summary = formatServiceCheckSummary(
            mapOf("YouTube" to 204, "Instagram" to 200, "Telegram Web" to 401)
        )
        assertTrue(summary.contains("Telegram Web ✗ HTTP 401"))
    }

    @Test
    fun telegramWebRedirectConfirmsServiceReachability() {
        val summary = formatServiceCheckSummary(
            mapOf("YouTube" to 204, "Instagram" to 200, "Telegram Web" to 302)
        )
        assertTrue(summary.contains("Telegram Web ✓"))
    }

    @Test
    fun telegramServerErrorsAreNotReportedAsWorking() {
        val summary = formatServiceCheckSummary(
            mapOf("YouTube" to 204, "Instagram" to 200, "Telegram Web" to 503)
        )
        assertTrue(summary.contains("Telegram Web ✗ HTTP 503"))
    }

    @Test
    fun physicalProbeNetworkMustHaveInternetAndMustNotBeVpn() {
        assertTrue(isEligibleProxyProbeNetwork(true, false, true, false, false))
        assertTrue(isEligibleProxyProbeNetwork(true, false, false, true, false))
        assertTrue(!isEligibleProxyProbeNetwork(true, true, true, false, false))
        assertTrue(!isEligibleProxyProbeNetwork(false, false, true, false, false))
        assertTrue(!isEligibleProxyProbeNetwork(true, false, false, false, false))
    }

    @Test
    fun cardStatusParserDistinguishesServiceStates() {
        val status = "Проверен через HTTPS-туннель · YouTube ✓ · Instagram ✗ HTTP 403 · Telegram Web ❗ нет ответа"
        assertEquals("✓", serviceStatusForDisplay(status, "YouTube"))
        assertEquals("✕", serviceStatusForDisplay(status, "Instagram"))
        assertEquals("!", serviceStatusForDisplay(status, "Telegram Web"))
    }
}
