package com.happ.proxyfinder

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ServiceCheckSummaryTest {
    @Test
    fun nativeLibraryLinkageFailureIsReportedWithoutThrowing() {
        val message = probeFailureStatus(UnsatisfiedLinkError("missing native library"))
        assertTrue(message.contains("sing-box"))
        assertTrue(message.contains("missing native library"))
    }

    @Test
    fun ordinaryProbeFailureKeepsItsDiagnostic() {
        val message = probeFailureStatus(IllegalStateException("listener did not start"))
        assertTrue(message.contains("listener did not start"))
        assertTrue(!message.contains("нативного движка"))
    }

    @Test
    fun reportsAccessibleBlockedAndUnavailableServicesSeparately() {
        val summary = formatServiceCheckSummary(
            mapOf("YouTube" to 204, "Instagram" to 403, "Telegram" to null)
        )
        assertTrue(summary.contains("YouTube ✓"))
        assertTrue(summary.contains("Instagram ✗ HTTP 403"))
        assertTrue(summary.contains("Telegram ❗ нет ответа"))
        assertTrue(!summary.contains("ChatGPT"))
    }

    @Test
    fun telegramApiUnauthorizedResponseConfirmsTelegramApiIsReachable() {
        val summary = formatServiceCheckSummary(
            mapOf("YouTube" to 204, "Instagram" to 200, "Telegram" to 401)
        )
        assertTrue(summary.contains("Telegram ✓"))
    }

    @Test
    fun telegramForbiddenResponseIsReportedAsBlocked() {
        val summary = formatServiceCheckSummary(
            mapOf("YouTube" to 204, "Instagram" to 200, "Telegram" to 403)
        )
        assertTrue(summary.contains("Telegram ✗ HTTP 403"))
    }

    @Test
    fun telegramRedirectConfirmsServiceReachability() {
        val summary = formatServiceCheckSummary(
            mapOf("YouTube" to 204, "Instagram" to 200, "Telegram" to 302)
        )
        assertTrue(summary.contains("Telegram ✓"))
    }

    @Test
    fun telegramServerErrorsAreNotReportedAsWorking() {
        val summary = formatServiceCheckSummary(
            mapOf("YouTube" to 204, "Instagram" to 200, "Telegram" to 503)
        )
        assertTrue(summary.contains("Telegram ✗ HTTP 503"))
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
        val status = "Проверен через HTTPS-туннель · YouTube ✓ · Instagram ✗ HTTP 403 · Telegram ❗ нет ответа"
        assertEquals("✓", serviceStatusForDisplay(status, "YouTube"))
        assertEquals("✕", serviceStatusForDisplay(status, "Instagram"))
        assertEquals("!", serviceStatusForDisplay(status, "Telegram"))
    }
}
