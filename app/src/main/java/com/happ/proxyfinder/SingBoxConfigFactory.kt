package com.happ.proxyfinder

import org.json.JSONArray
import org.json.JSONObject
import java.net.URI
import java.net.URLDecoder
import java.util.Locale

/**
 * Converts only configurations whose complete outbound parameters are available into a
 * sing-box outbound. Unsupported transports are rejected rather than silently downgraded.
 */
internal fun singBoxOutboundForProbe(item: ProxyItem): JSONObject? = runCatching {
    val raw = item.rawConfig.trim()
    require(raw.isNotBlank())
    val outbound = if (raw.startsWith("{")) {
        structuredOutbound(raw, item)
    } else {
        uriOutbound(raw, item)
    } ?: return null
    outbound.put("tag", "probe-${item.id}")
    outbound
}.getOrNull()

private fun structuredOutbound(raw: String, item: ProxyItem): JSONObject? {
    val source = JSONObject(raw)
    val type = source.optString("type").ifBlank { source.optString("protocol") }
        .lowercase(Locale.ROOT)
    val normalized = when (type) {
        "ss" -> "shadowsocks"
        "hy2" -> "hysteria2"
        "socks5", "socks4", "socks4a" -> "socks"
        else -> type
    }
    if (normalized !in SUPPORTED_TYPES) return null
    val outbound = JSONObject(source.toString())
    outbound.remove("name")
    outbound.remove("remarks")
    outbound.remove("protocol")
    outbound.put("type", normalized)
    if (!outbound.has("server")) outbound.put("server", item.host)
    if (!outbound.has("server_port")) outbound.put("server_port", item.port)
    if (outbound.optString("server") != item.host || outbound.optInt("server_port") != item.port) return null

    // Clash-style aliases are normalized to sing-box's schema.
    if (normalized == "shadowsocks" && !outbound.has("method") && source.has("cipher")) {
        outbound.put("method", source.getString("cipher"))
    }
    if (normalized == "socks" && !outbound.has("version")) {
        outbound.put("version", if (type == "socks4" || type == "socks4a") "4" else "5")
    }
    if (source.optBoolean("tls") && outbound.optJSONObject("tls") == null) {
        val tls = JSONObject().put("enabled", true)
        source.optString("servername").takeIf { it.isNotBlank() }?.let { tls.put("server_name", it) }
        if (source.optBoolean("skip-cert-verify")) tls.put("insecure", true)
        source.optString("client-fingerprint").takeIf { it.isNotBlank() }?.let {
            tls.put("utls", JSONObject().put("enabled", true).put("fingerprint", it))
        }
        outbound.put("tls", tls)
    }
    source.optJSONObject("ws-opts")?.let { ws ->
        val transport = JSONObject().put("type", "ws")
        ws.optString("path").takeIf { it.isNotBlank() }?.let { transport.put("path", it) }
        ws.optJSONObject("headers")?.let { transport.put("headers", it) }
        outbound.put("transport", transport)
    }
    source.optJSONObject("grpc-opts")?.let { grpc ->
        outbound.put("transport", JSONObject().put("type", "grpc")
            .put("service_name", grpc.optString("grpc-service-name")))
    }
    if (normalized == "vless" && outbound.optString("security") == "reality") return null
    return outbound
}

private fun uriOutbound(raw: String, item: ProxyItem): JSONObject? {
    val scheme = raw.substringBefore("://").lowercase(Locale.ROOT)
    val uri = runCatching { URI(raw) }.getOrNull()
    val query = parseQuery(uri?.rawQuery.orEmpty())
    val base = JSONObject().put("server", item.host).put("server_port", item.port)
    fun decodedUserInfo(): String = decode(uri?.rawUserInfo.orEmpty())
    fun tls(serverName: String = query["sni"].orEmpty(), allowInsecure: Boolean = false): JSONObject {
        val value = JSONObject().put("enabled", true)
        serverName.takeIf { it.isNotBlank() }?.let { value.put("server_name", it) }
        if (allowInsecure || query["allowInsecure"] == "1" || query["insecure"] == "1") {
            value.put("insecure", true)
        }
        query["alpn"]?.takeIf { it.isNotBlank() }?.let {
            value.put("alpn", JSONArray(it.split(',').map(String::trim).filter(String::isNotBlank)))
        }
        query["fp"]?.takeIf { it.isNotBlank() && it != "none" }?.let {
            value.put("utls", JSONObject().put("enabled", true).put("fingerprint", it))
        }
        if (query["security"] == "reality" || query.containsKey("pbk")) {
            val reality = JSONObject().put("enabled", true)
            query["pbk"]?.takeIf { it.isNotBlank() }?.let { reality.put("public_key", it) }
            query["sid"]?.takeIf { it.isNotBlank() }?.let { reality.put("short_id", it) }
            value.put("reality", reality)
        }
        return value
    }
    fun transport(): JSONObject? {
        return when (query["type"]?.lowercase(Locale.ROOT).orEmpty()) {
            "", "tcp", "raw" -> null
            "ws", "websocket" -> JSONObject().put("type", "ws")
                .put("path", query["path"].orEmpty().ifBlank { "/" })
                .apply { query["host"]?.takeIf { it.isNotBlank() }?.let { put("headers", JSONObject().put("Host", it)) } }
            "grpc" -> JSONObject().put("type", "grpc")
                .put("service_name", query["serviceName"] ?: query["service_name"] ?: query["path"].orEmpty().trimStart('/'))
            "httpupgrade" -> JSONObject().put("type", "httpupgrade")
                .put("path", query["path"].orEmpty().ifBlank { "/" })
                .apply { query["host"]?.takeIf { it.isNotBlank() }?.let { put("host", it) } }
            "http", "h2" -> JSONObject().put("type", "http")
                .put("path", query["path"].orEmpty().ifBlank { "/" })
                .put("host", JSONArray(listOf(query["host"] ?: query["sni"] ?: item.host)))
            else -> null
        }
    }

    when (scheme) {
        "vless" -> {
            val uuid = decodedUserInfo().substringBefore(':')
            require(UUID_PATTERN.matches(uuid))
            val network = query["type"]?.lowercase(Locale.ROOT).orEmpty()
            if (network in UNSUPPORTED_TRANSPORTS) return null
            val security = query["security"]?.lowercase(Locale.ROOT).orEmpty()
            require(security in setOf("", "none", "tls", "reality"))
            base.put("type", "vless").put("uuid", uuid).put("network", "tcp")
            query["flow"]?.takeIf { it.isNotBlank() }?.let { base.put("flow", it) }
            if (security == "tls" || security == "reality") base.put("tls", tls())
            transport()?.let { base.put("transport", it) }
        }
        "vmess" -> {
            val encoded = raw.substringAfter("://").substringBefore('#').substringBefore('?')
            val decoded = decodeBase64(encoded) ?: return null
            val data = JSONObject(decoded)
            val host = data.optString("add")
            val port = data.opt("port")?.toString()?.toIntOrNull() ?: return null
            val uuid = data.optString("id")
            require(host == item.host && port == item.port && UUID_PATTERN.matches(uuid))
            base.put("type", "vmess").put("uuid", uuid)
                .put("security", data.optString("scy").ifBlank { "auto" })
                .put("alter_id", data.optInt("aid", 0))
            val network = data.optString("net").lowercase(Locale.ROOT)
            if (network in UNSUPPORTED_TRANSPORTS) return null
            when (network) {
                "ws" -> base.put("transport", JSONObject().put("type", "ws")
                    .put("path", data.optString("path", "/"))
                    .put("headers", JSONObject().put("Host", data.optString("host"))))
                "grpc" -> base.put("transport", JSONObject().put("type", "grpc")
                    .put("service_name", data.optString("path")))
                "http", "h2" -> base.put("transport", JSONObject().put("type", "http")
                    .put("path", data.optString("path", "/"))
                    .put("host", JSONArray(listOf(data.optString("host").ifBlank { host }))))
                "", "tcp" -> Unit
                else -> return null
            }
            if (data.optString("tls").equals("tls", true) || data.optString("tls").equals("reality", true)) {
                base.put("tls", JSONObject().put("enabled", true)
                    .put("server_name", data.optString("sni").ifBlank { data.optString("host") }))
            }
        }
        "trojan" -> {
            val password = decodedUserInfo()
            require(password.isNotBlank())
            base.put("type", "trojan").put("password", password).put("tls", tls(item.host))
            transport()?.let { base.put("transport", it) }
        }
        "ss" -> {
            val userInfo = decodedUserInfo()
            val credentials = if (userInfo.contains(':')) userInfo else {
                val whole = decodeBase64(raw.substringAfter("://").substringBefore('@').substringBefore('#').substringBefore('?'))
                    ?: return null
                whole.substringBefore('@')
            }
            val method = credentials.substringBefore(':')
            val password = credentials.substringAfter(':', "")
            require(method.isNotBlank() && password.isNotBlank())
            base.put("type", "shadowsocks").put("method", method).put("password", password)
            query["plugin"]?.takeIf { it.isNotBlank() }?.let { plugin ->
                val parts = plugin.split(';')
                if (parts.first() !in setOf("obfs-local", "v2ray-plugin")) return null
                base.put("plugin", parts.first()).put("plugin_opts", parts.drop(1).joinToString(";"))
            }
        }
        "hysteria2", "hy2" -> {
            val password = decodedUserInfo()
            require(password.isNotBlank())
            base.put("type", "hysteria2").put("password", password).put("tls", tls(item.host))
            query["obfs"]?.takeIf { it.isNotBlank() }?.let { obfs ->
                require(obfs == "salamander")
                base.put("obfs", JSONObject().put("type", obfs).put("password", query["obfs-password"].orEmpty()))
            }
            query["upmbps"]?.toIntOrNull()?.let { base.put("up_mbps", it) }
            query["downmbps"]?.toIntOrNull()?.let { base.put("down_mbps", it) }
        }
        "hysteria" -> {
            base.put("type", "hysteria").put("tls", tls(item.host))
            decodedUserInfo().takeIf { it.isNotBlank() }?.let { base.put("auth_str", it) }
            query["obfs"]?.takeIf { it.isNotBlank() }?.let { base.put("obfs", it) }
            query["upmbps"]?.toIntOrNull()?.let { base.put("up_mbps", it) }
            query["downmbps"]?.toIntOrNull()?.let { base.put("down_mbps", it) }
        }
        "tuic" -> {
            val credentials = decodedUserInfo()
            val uuid = credentials.substringBefore(':')
            val password = credentials.substringAfter(':', "")
            require(UUID_PATTERN.matches(uuid) && password.isNotBlank())
            base.put("type", "tuic").put("uuid", uuid).put("password", password)
                .put("tls", tls(item.host))
            query["congestion_control"]?.takeIf { it.isNotBlank() }?.let { base.put("congestion_control", it) }
            query["udp_relay_mode"]?.takeIf { it.isNotBlank() }?.let { base.put("udp_relay_mode", it) }
            query["heartbeat"]?.takeIf { it.isNotBlank() }?.let { base.put("heartbeat", it) }
        }
        "anytls" -> {
            val password = decodedUserInfo()
            require(password.isNotBlank())
            base.put("type", "anytls").put("password", password).put("tls", tls(item.host))
        }
        "socks", "socks5", "socks4", "socks4a" -> {
            base.put("type", "socks").put("version", if (scheme.startsWith("socks4")) "4" else "5")
            val credentials = decodedUserInfo()
            if (credentials.isNotBlank()) {
                base.put("username", credentials.substringBefore(':'))
                if (!scheme.startsWith("socks4")) base.put("password", credentials.substringAfter(':', ""))
            }
        }
        "http", "https" -> {
            base.put("type", "http")
            val credentials = decodedUserInfo()
            if (credentials.isNotBlank()) {
                base.put("username", credentials.substringBefore(':'))
                base.put("password", credentials.substringAfter(':', ""))
            }
            if (scheme == "https") base.put("tls", tls(item.host))
        }
        "ssh" -> {
            base.put("type", "ssh")
            val credentials = decodedUserInfo()
            base.put("user", credentials.substringBefore(':').ifBlank { "root" })
            credentials.substringAfter(':', "").takeIf { it.isNotBlank() }?.let { base.put("password", it) }
            query["private_key"]?.takeIf { it.isNotBlank() }?.let { base.put("private_key", it) }
        }
        "wireguard" -> {
            val privateKey = decodedUserInfo()
            val publicKey = query["public_key"] ?: query["publicKey"]
            val address = query["address"] ?: query["local_address"]
            require(privateKey.isNotBlank() && !publicKey.isNullOrBlank() && !address.isNullOrBlank())
            base.put("type", "wireguard").put("private_key", privateKey)
                .put("peer_public_key", publicKey)
                .put("local_address", JSONArray(address.split(',').map(String::trim)))
            query["pre_shared_key"]?.takeIf { it.isNotBlank() }?.let { base.put("pre_shared_key", it) }
            query["mtu"]?.toIntOrNull()?.let { base.put("mtu", it) }
            query["reserved"]?.takeIf { it.isNotBlank() }?.let { value ->
                base.put("reserved", JSONArray(value.split(',').mapNotNull { it.trim().toIntOrNull() }))
            }
        }
        else -> return null
    }
    return base
}

private fun parseQuery(raw: String): Map<String, String> {
    if (raw.isBlank()) return emptyMap()
    val result = linkedMapOf<String, String>()
    raw.split('&').forEach { part ->
        if (part.isBlank()) return@forEach
        val key = decode(part.substringBefore('=')).lowercase(Locale.ROOT)
        val value = decode(part.substringAfter('=', ""))
        if (key.isNotBlank() && !result.containsKey(key)) result[key] = value
    }
    return result
}

private fun decode(value: String): String = runCatching {
    URLDecoder.decode(value.replace("+", "%2B"), "UTF-8")
}.getOrDefault(value)

private fun decodeBase64(value: String): String? = runCatching {
    val normalized = value.trim().replace('-', '+').replace('_', '/').substringBefore('=')
    require(normalized.isNotEmpty() && normalized.length % 4 != 1)
    val alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/"
    val output = java.io.ByteArrayOutputStream()
    var accumulator = 0
    var bitCount = 0
    normalized.forEach { character ->
        val digit = alphabet.indexOf(character)
        require(digit >= 0)
        accumulator = (accumulator shl 6) or digit
        bitCount += 6
        if (bitCount >= 8) {
            bitCount -= 8
            output.write((accumulator shr bitCount) and 0xff)
            accumulator = accumulator and ((1 shl bitCount) - 1)
        }
    }
    String(output.toByteArray(), Charsets.UTF_8)
}.getOrNull()

private val SUPPORTED_TYPES = setOf(
    "vless", "vmess", "trojan", "shadowsocks", "socks", "http",
    "hysteria", "hysteria2", "tuic", "anytls", "wireguard", "ssh"
)
private val UNSUPPORTED_TRANSPORTS = setOf("xhttp", "kcp", "mkcp", "quic", "juicity")
private val UUID_PATTERN = Regex("^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$")
