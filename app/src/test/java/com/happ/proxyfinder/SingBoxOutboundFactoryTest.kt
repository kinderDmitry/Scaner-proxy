package com.happ.proxyfinder

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class SingBoxOutboundFactoryTest {
    private fun item(protocol: String, raw: String, host: String = "node.example", port: Int = 443) =
        ProxyItem("id", host, port, protocol, "test", raw)

    @Test
    fun convertsVlessRealityAndWebSocketTransport() {
        val outbound = singBoxOutboundForProbe(
            item("VLESS", "vless://11111111-1111-4111-8111-111111111111@node.example:443?type=ws&security=reality&sni=cdn.example&fp=chrome&pbk=publicKey&sid=abcd&path=%2Fedge&host=cdn.example")
        )
        assertNotNull(outbound)
        assertEquals("vless", outbound!!.getString("type"))
        assertEquals("11111111-1111-4111-8111-111111111111", outbound.getString("uuid"))
        assertEquals("abcd", outbound.getJSONObject("tls").getJSONObject("reality").getString("short_id"))
        assertEquals("ws", outbound.getJSONObject("transport").getString("type"))
    }

    @Test
    fun convertsVmessWebSocketTls() {
        val json = """{"v":"2","ps":"vmess","add":"vmess.example","port":"443","id":"11111111-1111-4111-8111-111111111111","aid":"0","scy":"auto","net":"ws","tls":"tls","sni":"cdn.example","path":"/ws","host":"cdn.example"}"""
        val encoded = java.util.Base64.getEncoder().withoutPadding().encodeToString(json.toByteArray())
        val outbound = singBoxOutboundForProbe(item("VMESS", "vmess://$encoded", host = "vmess.example"))
        assertNotNull(outbound)
        assertEquals("vmess", outbound!!.getString("type"))
        assertEquals("ws", outbound.getJSONObject("transport").getString("type"))
        assertEquals("cdn.example", outbound.getJSONObject("tls").getString("server_name"))
    }

    @Test
    fun convertsSocks5WithoutCredentials() {
        val outbound = singBoxOutboundForProbe(item("SOCKS5", "socks5://node.example:1080", port = 1080))
        assertNotNull(outbound)
        assertEquals("socks", outbound!!.getString("type"))
        assertEquals("5", outbound.getString("version"))
    }

    @Test
    fun decodesHappBase64SocksCredentials() {
        val unauthenticated = singBoxOutboundForProbe(
            item("SOCKS5", "socks://Og==@node.example:1080", port = 1080)
        )
        assertNotNull(unauthenticated)
        assertEquals(false, unauthenticated!!.has("username"))
        assertEquals(false, unauthenticated.has("password"))

        val encoded = java.util.Base64.getEncoder().withoutPadding()
            .encodeToString("alice:p@ss".toByteArray(Charsets.UTF_8))
        val authenticated = singBoxOutboundForProbe(
            item("SOCKS5", "socks://$encoded@node.example:1080", port = 1080)
        )
        assertNotNull(authenticated)
        assertEquals("alice", authenticated!!.getString("username"))
        assertEquals("p@ss", authenticated.getString("password"))
    }

    @Test
    fun convertsTrojanTls() {
        val outbound = singBoxOutboundForProbe(item("TROJAN", "trojan://secret@node.example:443?sni=cdn.example"))
        assertNotNull(outbound)
        assertEquals("trojan", outbound!!.getString("type"))
        assertEquals("secret", outbound.getString("password"))
        assertEquals("cdn.example", outbound.getJSONObject("tls").getString("server_name"))
    }

    @Test
    fun convertsHysteria2AndTuic() {
        val hy2 = singBoxOutboundForProbe(item("Hysteria2", "hysteria2://secret@node.example:443?sni=cdn.example&obfs=salamander&obfs-password=pass"))
        assertNotNull(hy2)
        assertEquals("hysteria2", hy2!!.getString("type"))
        assertEquals("salamander", hy2.getJSONObject("obfs").getString("type"))

        val tuic = singBoxOutboundForProbe(item("TUIC", "tuic://11111111-1111-4111-8111-111111111111:secret@node.example:443?sni=cdn.example&congestion_control=bbr"))
        assertNotNull(tuic)
        assertEquals("tuic", tuic!!.getString("type"))
        assertEquals("bbr", tuic.getString("congestion_control"))
    }

    @Test
    fun convertsClashStyleVmessAndHysteria2ObjectsToSingBoxSchema() {
        val vmess = """{"type":"vmess","name":"vmess","server":"node.example","port":443,"uuid":"11111111-1111-4111-8111-111111111111","alterId":0,"cipher":"auto","tls":true,"servername":"cdn.example","network":"ws","ws-opts":{"path":"/ws","headers":{"Host":"cdn.example"}}}"""
        val vmessOutbound = singBoxOutboundForProbe(item("VMESS", vmess))
        assertNotNull(vmessOutbound)
        assertEquals("auto", vmessOutbound!!.getString("security"))
        assertEquals("ws", vmessOutbound.getJSONObject("transport").getString("type"))
        assertEquals("cdn.example", vmessOutbound.getJSONObject("tls").getString("server_name"))
        assertEquals(false, vmessOutbound.has("alterId"))
        assertEquals(false, vmessOutbound.has("ws-opts"))

        val hy2 = """{"type":"hysteria2","name":"hy2","server":"node.example","port":443,"password":"secret","sni":"cdn.example","obfs":"salamander","obfs-password":"pass"}"""
        val hy2Outbound = singBoxOutboundForProbe(item("Hysteria2", hy2))
        assertNotNull(hy2Outbound)
        assertEquals("salamander", hy2Outbound!!.getJSONObject("obfs").getString("type"))
        assertEquals("cdn.example", hy2Outbound.getJSONObject("tls").getString("server_name"))
    }

    @Test
    fun rejectsUnsupportedShadowsocksRAndXhttp() {
        assertNull(singBoxOutboundForProbe(item("ShadowsocksR", "ssr://opaque")))
        assertNull(singBoxOutboundForProbe(item("VLESS", "vless://11111111-1111-4111-8111-111111111111@node.example:443?type=xhttp&security=reality&pbk=key")))
    }

    @Test
    fun acceptsOnlySingBoxStructuredOutboundTypes() {
        val raw = """{"type":"shadowsocks","tag":"old","server":"node.example","server_port":8388,"method":"2022-blake3-aes-128-gcm","password":"secret"}"""
        val outbound = singBoxOutboundForProbe(item("Shadowsocks", raw, "node.example", 8388))
        assertNotNull(outbound)
        assertEquals("shadowsocks", outbound!!.getString("type"))
        assertEquals("probe-id", outbound.getString("tag"))
    }
}
