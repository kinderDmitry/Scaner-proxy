package com.happ.proxyfinder

import org.junit.Assert.assertTrue
import org.junit.Test

class ServiceCheckSummaryTest {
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
    fun telegramUnauthorizedApiResponseStillConfirmsReachability() {
        val summary = formatServiceCheckSummary(
            mapOf("YouTube" to 204, "Instagram" to 200, "Telegram" to 401)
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
}
