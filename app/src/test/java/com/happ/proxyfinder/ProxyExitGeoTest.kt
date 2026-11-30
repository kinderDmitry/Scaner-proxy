package com.happ.proxyfinder

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ProxyExitGeoTest {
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
