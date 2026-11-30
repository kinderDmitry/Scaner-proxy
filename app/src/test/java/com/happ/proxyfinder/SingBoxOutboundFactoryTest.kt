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
        assertEquals("reality", outbound.getJSONObject("tls").getJSONObject("reality").getString("short_id").let { if (it == "abcd") "reality" else "" })
        assertEquals("ws", outbound.getJSONObject("transport").getString("type"))
    }

    @Test
    fun convertsVmessWebSocketTls() {
        val json = """{"v":"2","ps":"vmess","add":"vmess.example","port":"443","id":"11111111-1111-4111-8111-111111111111","aid":"0","scy":"auto","net":"ws","tls":"tls","sni":"cdn.example","path":"/ws","host":"cdn.example"}"""
        val encoded = android.util.Base64.encodeToString(json.toByteArray(), android.util.Base64.NO_WRAP)
        val outbound = singBoxOutboundForProbe(item("VMESS", "vmess://$encoded"))
        assertNotNull(outbound)
        assertEquals("vmess", outbound!!.getString("type"))
        assertEquals("ws", outbound.getJSONObject("transport").getString("type"))
        assertEquals("cdn.example", outbound.getJSONObject("tls").getString("server_name"))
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
