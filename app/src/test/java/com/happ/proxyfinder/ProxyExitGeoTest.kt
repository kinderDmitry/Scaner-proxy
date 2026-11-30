package com.happ.proxyfinder

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ProxyExitGeoTest {
    @Test
    fun verifiedProxyNeverFallsBackToItsEndpointHostLocation() {
        val verified = ProxyItem(
            id = "verified", host = "proxy.example", port = 443, protocol = "VLESS",
            source = "test", rawConfig = "vless://11111111-1111-4111-8111-111111111111@proxy.example:443",
            checkStatus = "Проверен через sing-box · HTTP 204", latencyMs = 42, checkedAt = 1L
        )
        val unverified = verified.copy(id = "pending", checkStatus = "Не проверен", latencyMs = null)
        assertFalse(shouldUseEndpointGeoFallback(verified))
        assertTrue(shouldUseEndpointGeoFallback(unverified))
    }

    @Test
    fun parsesIpWhoIsExitLocation() {
        val result = parseProxyExitGeo(
            "ipwho.is",
            JSONObject("""{"success":true,"country":"Germany","country_code":"DE","city":"Frankfurt am Main"}""")
        )
        assertEquals("Germany", result?.country)
        assertEquals("DE", result?.countryCode)
        assertEquals("Frankfurt am Main", result?.city)
    }

    @Test
    fun fallsBackWhenPrimaryGeoProviderRejectsLookup() {
        assertNull(parseProxyExitGeo(
            "ipwho.is",
            JSONObject("""{"success":false,"message":"Rate limited"}""")
        ))
    }

    @Test
    fun parsesIpApiFallbackAndAllowsUnknownCity() {
        val result = parseProxyExitGeo(
            "ipapi.co",
            JSONObject("""{"country_name":"Netherlands","country_code":"NL","city":null}""")
        )
        assertEquals("Netherlands", result?.country)
        assertEquals("NL", result?.countryCode)
        assertEquals("", result?.city)
    }
}
