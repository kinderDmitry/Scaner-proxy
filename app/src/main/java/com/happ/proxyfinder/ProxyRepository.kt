package com.happ.proxyfinder

import android.content.Context
import android.content.ContentValues
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.net.InetSocketAddress
import java.net.Socket
import javax.net.SocketFactory
import java.net.Proxy
import java.net.URL
import java.net.URI
import android.util.Base64
import java.util.Locale
import java.io.FilterInputStream
import java.io.InputStream

/**
 * Combines independent GeoIP responses. Country is selected by ISO-code consensus;
 * city is only shown when multiple providers agree, except for a single-source fallback.
 */
internal fun mergeGeoProviderResults(
    results: List<Triple<String, String, String>?>
): Triple<String, String, String>? {
    val valid = results.filterNotNull().filter { it.first.isNotBlank() }
    if (valid.isEmpty()) return null

    val coded = valid.filter { it.second.length == 2 && it.second.all(Char::isLetter) }
    val countryGroups = coded.groupBy { it.second.uppercase(Locale.ROOT) }
    val winningCountry = countryGroups.maxByOrNull { it.value.size }
    val selected = if (winningCountry != null && winningCountry.value.size >= 2) winningCountry.value else listOf(valid.first())
    val country = selected.firstOrNull { it.first.isNotBlank() }?.first ?: valid.first().first
    val code = winningCountry?.key?.takeIf { winningCountry.value.size >= 2 }
        ?: selected.firstOrNull { it.second.length == 2 }?.second?.uppercase(Locale.ROOT).orEmpty()
    val cityGroups = selected.filter { it.third.isNotBlank() }
        .groupBy { it.third.trim().lowercase(Locale.ROOT) }
    val city = cityGroups.values.maxByOrNull { it.size }?.let { best ->
        if (best.size >= 2 || selected.size == 1) best.first().third else ""
    }.orEmpty()
    return Triple(country, code, city)
}

/**
 * Public-feed routing for the protocol selector. Generic and mixed feeds may contain
 * SOCKS5/VLESS URIs too; excluding them here silently skipped globally published nodes.
 */
internal fun isPublicFeedEligibleForProtocol(
    sourceProtocol: String?,
    sourceName: String,
    requestedProtocol: String
): Boolean {
    val sourceType = sourceProtocol?.trim()?.lowercase(Locale.ROOT)
    val requested = requestedProtocol.trim().uppercase(Locale.ROOT)
    return when (requested) {
        "SOCKS5" -> sourceType == null || sourceType == "mixed" || sourceType == "socks5"
        "SOCKS4" -> sourceType == "socks4"
        "HTTP" -> sourceType == "http"
        "HTTPS" -> sourceType == "https"
        "HYSTERIA2" -> sourceType == "hysteria2" || sourceType == "mixed"
        "TUIC" -> sourceType == "tuic" || sourceType == "mixed"
        "TROJAN" -> sourceType == "trojan" || sourceType == "mixed" || sourceName.contains("3inker", true)
        "VLESS" -> sourceType == null || sourceType == "vless" || sourceType == "mixed" ||
            sourceName.contains("Vless", true) || sourceName.contains("3inker", true) ||
            sourceName.contains("Pawdroid", true) || sourceName.contains("SylphNet", true)
        "VMESS" -> sourceType == "vmess" || sourceType == "mixed" ||
            sourceName.contains("3inker", true) || sourceName.contains("Pawdroid", true) ||
            sourceName.contains("SylphNet", true)
        "SHADOWSOCKS" -> sourceType == "mixed" || sourceName.contains("3inker", true) ||
            sourceName.contains("Pawdroid", true)
        "SHADOWSOCKSR", "HYSTERIA", "ANYTLS", "JUICITY", "WIREGUARD", "SSH" ->
            sourceType == "mixed" || sourceType == null
        else -> false
    }
}

/** Enforces a hard byte ceiling even when a remote feed uses chunked transfer encoding. */
internal class BoundedInputStream(input: InputStream, private val maxBytes: Long) : FilterInputStream(input) {
    private var bytesRead = 0L

    init {
        require(maxBytes >= 0L)
    }

    override fun read(): Int {
        if (bytesRead >= maxBytes) {
            if (super.read() == -1) return -1
            throw java.io.IOException("Превышен лимит источника")
        }
        val value = super.read()
        if (value >= 0) bytesRead++
        return value
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        val remaining = maxBytes - bytesRead
        if (remaining <= 0L) return read()
        val count = super.read(buffer, offset, minOf(length.toLong(), remaining).toInt())
        if (count > 0) bytesRead += count
        return count
    }
}

/** Fetches public configuration feeds. Feed contents are untrusted input and are never executed. */

internal fun formatServiceCheckSummary(statuses: Map<String, Int?>): String {
    val labels = listOf("YouTube", "Instagram", "Telegram")
    return labels.joinToString(" · ") { name ->
        val status = statuses[name]
        when {
            status == null -> "$name ❗ нет ответа"
            status in 200..399 || name == "Telegram" && status == 401 -> "$name ✓"
            else -> "$name ✗ HTTP $status"
        }
    }
}

internal fun serviceStatusForDisplay(checkStatus: String, service: String): String = when {
    checkStatus.contains("$service ✓") -> "✓"
    checkStatus.contains("$service ✗") -> "✕"
    checkStatus.contains("$service ❗") -> "!"
    else -> "—"
}

internal fun isEligibleProxyProbeNetwork(
    hasInternet: Boolean,
    isVpn: Boolean,
    hasWifi: Boolean,
    hasCellular: Boolean,
    hasEthernet: Boolean
): Boolean = hasInternet && !isVpn && (hasWifi || hasCellular || hasEthernet)


class ProxyRepository(private val context: Context) {
    private val prefs = context.getSharedPreferences("proxy_finder", Context.MODE_PRIVATE)
    private val store = ProxyStore(context)


    // Verified public feeds. Large all.txt bundles are intentionally avoided on mobile;
    // protocol-specific and quality-ranked bundles provide a better signal-to-bandwidth ratio.
    private val sources = listOf(
        Source("Morpheus · Best", "https://raw.githubusercontent.com/morpheusadam/v2ray-config/main/subs/bundles/best.txt", protocol = "mixed"),
        Source("Morpheus · Lite", "https://raw.githubusercontent.com/morpheusadam/v2ray-config/main/subs/bundles/lite.txt", protocol = "mixed"),
        Source("Morpheus · Mini", "https://raw.githubusercontent.com/morpheusadam/v2ray-config/main/subs/bundles/mini.txt", protocol = "mixed"),
        Source("Morpheus · Trojan", "https://raw.githubusercontent.com/morpheusadam/v2ray-config/main/subs/bundles/trojan.txt", protocol = "trojan"),
        Source("Morpheus · Hysteria2", "https://raw.githubusercontent.com/morpheusadam/v2ray-config/main/subs/bundles/hysteria2.txt", protocol = "hysteria2"),
        Source("Morpheus · TUIC", "https://raw.githubusercontent.com/morpheusadam/v2ray-config/main/subs/bundles/tuic.txt", protocol = "tuic"),
        Source("3inker · Проверенные RU", "https://raw.githubusercontent.com/3inker/v2ray-subscription/main/subs/all_ru.txt"),
        Source("3inker · Проверенные международные", "https://raw.githubusercontent.com/3inker/v2ray-subscription/main/subs/all_not_ru.txt"),
        Source("3inker · AetrisVPN blacklist feed", "https://raw.githubusercontent.com/flaafix/AetrisVPN-black-list/refs/heads/main/configs.txt"),
        Source("3inker · AetrisVPN whitelist feed", "https://raw.githubusercontent.com/flaafix/AetrisVPN-white-list-lite/refs/heads/main/AetrisVPN.txt"),
        Source("3inker · FlareFeed", "https://gitverse.ru/api/repos/Nokls/FlareFeed/raw/branch/main/public/fastest.txt"),
        Source("3inker · VlessForU", "https://sub.vlessfo.ru/vlessforu/working_configs.txt"),
        Source("OpenProxyList · V2Ray", "https://raw.githubusercontent.com/roosterkid/openproxylist/main/V2RAY_RAW.txt"),
        Source("Pawdroid · Free servers", "https://raw.githubusercontent.com/Pawdroid/Free-servers/main/sub"),
        Source("Multi Proxy Config Fetcher · Public channels", "https://raw.githubusercontent.com/4n0nymou3/multi-proxy-config-fetcher/main/configs/proxy_configs.txt"),
        Source("Delta-Kronecker · TCP pass 013", "https://raw.githubusercontent.com/Delta-Kronecker/V2ray-Config/refs/heads/main/config/tcp-pass/batch_013.txt"),
        Source("Delta-Kronecker · TCP pass 014", "https://raw.githubusercontent.com/Delta-Kronecker/V2ray-Config/refs/heads/main/config/tcp-pass/batch_014.txt"),
        Source("Coldwater · Sub7", "https://raw.githubusercontent.com/coldwater-10/V2ray-Config/main/Sub7.txt"),
        Source("Sevcator · Mini", "https://raw.githubusercontent.com/sevcator/5ubscrpt10n/main/mini/m1n1-5ub-69.txt"),
        Source("SylphNet · Aggregated", "https://raw.githubusercontent.com/ProblemTheCode/SylphNet-public/main/sub/sub_plain.txt"),
        Source("TheSpeedX · SOCKS5", "https://raw.githubusercontent.com/TheSpeedX/PROXY-List/master/socks5.txt", "socks5"),
        Source("TheSpeedX · SOCKS4", "https://raw.githubusercontent.com/TheSpeedX/PROXY-List/master/socks4.txt", "socks4"),
        Source("TheSpeedX · HTTP", "https://raw.githubusercontent.com/TheSpeedX/PROXY-List/master/http.txt", "http"),
        Source("TheSpeedX · HTTPS", "https://raw.githubusercontent.com/TheSpeedX/PROXY-List/master/https.txt", "https"),
        Source("monosans · SOCKS5", "https://raw.githubusercontent.com/monosans/proxy-list/main/proxies/socks5.txt", "socks5"),
        Source("monosans · SOCKS4", "https://raw.githubusercontent.com/monosans/proxy-list/main/proxies/socks4.txt", "socks4"),
        Source("monosans · HTTP", "https://raw.githubusercontent.com/monosans/proxy-list/main/proxies/http.txt", "http"),
        Source("monosans · HTTPS", "https://raw.githubusercontent.com/monosans/proxy-list/main/proxies/https.txt", "https"),
        Source("Proxio · Live SOCKS5", "https://raw.githubusercontent.com/proxio-io/proxy-list/main/socks5.txt", "socks5"),
        Source("Proxmint · Revalidated SOCKS5", "https://raw.githubusercontent.com/proxmint/free-proxy-list/main/proxies/socks5.txt", "socks5"),
        Source("JetKai · Online SOCKS5", "https://raw.githubusercontent.com/jetkai/proxy-list/main/online-proxies/txt/proxies-socks5.txt", "socks5"),
        Source("Moleway · Live SOCKS5", "https://raw.githubusercontent.com/Moleway/Free-Proxy-List/main/socks5.txt", "socks5"),
        Source("Maximilian · Verified SOCKS5", "https://raw.githubusercontent.com/maximilianfeix/free-proxy-list/main/socks5.txt", "socks5"),
        Source("Trikiman · Public VLESS", "https://raw.githubusercontent.com/trikiman/vlessfilter/main/subs/vless/all.txt", "vless")
    )

    /**
     * Streams every parsed configuration to the caller as soon as it is discovered.
     * Feed contents are processed line-by-line; checked records are persisted by the caller.
     */
    suspend fun fetchStreaming(
        protocolFilters: Set<String>,
        onSource: suspend (String) -> Unit,
        onItem: suspend (ProxyItem) -> Unit
    ): FetchSummary = withContext(Dispatchers.IO) {
        val filters = protocolFilters.map { it.uppercase(Locale.ROOT) }.toSet()
        val allProtocols = filters.isEmpty() || "ВСЕ ТИПЫ" in filters
        val selectedSources = if (allProtocols) sources else sources.filter { source ->
            filters.any { filter -> isPublicFeedEligibleForProtocol(source.protocol, source.name, filter) }
        }
        val seen = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
        val sourceCounts = java.util.concurrent.ConcurrentHashMap<String, Int>()
        val sourceErrors = java.util.concurrent.ConcurrentHashMap<String, String>()
        val gate = Semaphore(4)
        coroutineScope {
            selectedSources.map { source -> async {
                gate.withPermit {
                    onSource(source.name)
                    try {
                        sourceCounts[source.name] = fetchSourceStreaming(source, seen, allProtocols, filters, onItem)
                    } catch (error: Exception) {
                        if (error is kotlinx.coroutines.CancellationException) throw error
                        sourceCounts[source.name] = 0
                        sourceErrors[source.name] = error.message?.take(100) ?: error.javaClass.simpleName
                    }
                }
            } }.awaitAll()
        }
        FetchSummary(seen.size, sourceCounts.toMap(), sourceErrors.toMap())
    }

    private suspend fun fetchSourceStreaming(
        source: Source,
        seen: MutableSet<String>,
        allProtocols: Boolean,
        filters: Set<String>,
        onItem: suspend (ProxyItem) -> Unit
    ): Int {
        val connection = URL(source.url).openConnection() as? java.net.HttpURLConnection
            ?: throw IllegalStateException("Источник не использует HTTP")
        try {
            connection.connectTimeout = 8000
            connection.readTimeout = 12000
            connection.instanceFollowRedirects = true
            connection.setRequestProperty("User-Agent", "PROXY-HUNTER-X/2.0 (Android)")
            connection.setRequestProperty("Accept", "text/plain,application/octet-stream,*/*")
            connection.setRequestProperty("Cache-Control", "no-cache")
            val status = connection.responseCode
            if (status !in 200..299) throw java.io.IOException("HTTP $status")

            val boundedInput = BoundedInputStream(connection.inputStream, MAX_SOURCE_BYTES.toLong())
            val buffered = java.io.BufferedInputStream(boundedInput)
            buffered.mark(512)
            val sampleBytes = ByteArray(256)
            val sampleLength = buffered.read(sampleBytes)
            buffered.reset()
            if (sampleLength <= 0) throw java.io.IOException("Пустой ответ")
            val sample = String(sampleBytes, 0, sampleLength, Charsets.UTF_8).trimStart('\uFEFF', ' ', '\t', '\r', '\n')
            val hasConfigScheme = Regex("(?i)^(vless|vmess|trojan|ss|ssr|socks|socks4|socks4a|socks5|http|https|hysteria|hysteria2|hy2|tuic|anytls|juicity|ssh|wireguard)://").containsMatchIn(sample)
            val compactSample = sample.filterNot(Char::isWhitespace).take(128)
            val looksBase64 = compactSample.length >= 32 && compactSample.all { it.isLetterOrDigit() || it in "+/=_-" }
            val decodedStream = if (source.protocol == null && !hasConfigScheme &&
                !sample.startsWith("#") && !sample.startsWith("//") && looksBase64
            ) android.util.Base64InputStream(buffered, android.util.Base64.DEFAULT) else buffered

            var count = 0
            val reader = java.io.BufferedReader(java.io.InputStreamReader(decodedStream, Charsets.UTF_8))
            try {
                reader.mark(65_536)
                val prefix = buildString {
                    repeat(20) {
                        val line = reader.readLine() ?: return@repeat
                        append(line).append('\n')
                    }
                }
                reader.reset()
                val structured = prefix.trimStart().startsWith("{") || prefix.trimStart().startsWith("[") ||
                    prefix.contains("proxies:") || prefix.contains("outbounds:")
                if (structured) {
                    val content = reader.readText()
                    if (content.length > MAX_SOURCE_BYTES) throw java.io.IOException("Превышен лимит конфигурации")
                    ConfigParser.parseConfigs(content, source.name).forEach { item ->
                        if (allProtocols || item.protocol.uppercase(Locale.ROOT) in filters) {
                            val key = item.rawConfig.trim()
                            if (key.isNotEmpty() && seen.add(key)) {
                                count++
                                onItem(item)
                            }
                        }
                    }
                } else {
                    suspend fun processLine(raw: String) {
                        val line = raw.trim().removePrefix("\uFEFF").substringBefore(" | ").trim()
                        if (line.isEmpty()) return
                        val candidate = if (source.protocol != null && !line.contains("://")) "${source.protocol}://$line" else line
                        val item = ConfigParser.parseConfig(candidate, source.name)
                        if (item != null && (allProtocols || item.protocol.uppercase(Locale.ROOT) in filters)) {
                            val key = item.rawConfig.trim()
                            if (key.isNotEmpty() && seen.add(key)) {
                                count++
                                onItem(item)
                            }
                        }
                    }
                    while (true) {
                        val raw = reader.readLine() ?: break
                        processLine(raw)
                    }
                }
            } finally {
                reader.close()
            }
            return count
        } finally {
            connection.disconnect()
        }
    }

    suspend fun fetch(protocolFilter: String = "Все типы", onSource: suspend (String) -> Unit): FetchResult =
        fetch(if (protocolFilter.equals("Все типы", ignoreCase = true)) emptySet() else setOf(protocolFilter), onSource)

    /** Downloads the union of required source feeds once, then filters parsed configs in memory. */
    suspend fun fetch(protocolFilters: Set<String>, onSource: suspend (String) -> Unit): FetchResult = withContext(Dispatchers.IO) {
        val filters = protocolFilters.map { it.uppercase(Locale.ROOT) }.toSet()
        val allProtocols = filters.isEmpty() || "ВСЕ ТИПЫ" in filters
        val selectedSources = if (allProtocols) sources else sources.filter { source ->
            filters.any { filter -> isPublicFeedEligibleForProtocol(source.protocol, source.name, filter) }
        }
        val gate = Semaphore(if (allProtocols) 4 else 3)
        val results = coroutineScope {
            selectedSources.map { source -> async {
                gate.withPermit {
                    onSource(source.name)
                    runCatching { SourceFetchResult(source.name, fetchSource(source), null) }
                        .getOrElse { error ->
                            SourceFetchResult(source.name, emptyList(), error.message?.take(100) ?: error.javaClass.simpleName)
                        }
                }
            } }.awaitAll()
        }
        val sourceCounts = results.associate { it.name to it.items.size }
        val sourceErrors = results.filter { it.error != null }.associate { it.name to it.error!! }
        val merged = linkedMapOf<String, ProxyItem>()
        results.flatMap { it.items }.asSequence()
            .filter { allProtocols || it.protocol.uppercase(Locale.ROOT) in filters }
            .forEach { item ->
                val key = item.rawConfig.trim()
                if (key.isNotEmpty() && !merged.containsKey(key)) merged[key] = item
            }
        val favorites = loadFavorites()
        FetchResult(merged.values.map { it.copy(favorite = favorites.contains(it.id)) }, sourceCounts, sourceErrors)
    }

    private fun fetchSource(source: Source): List<ProxyItem> {
        val connection = URL(source.url).openConnection() as? java.net.HttpURLConnection
            ?: throw IllegalStateException("Источник не использует HTTP")
        try {
            connection.connectTimeout = 8000
            connection.readTimeout = 12000
            connection.instanceFollowRedirects = true
            connection.setRequestProperty("User-Agent", "PROXY-HUNTER-X/2.0 (Android)")
            connection.setRequestProperty("Accept", "text/plain,application/octet-stream,*/*")
            connection.setRequestProperty("Cache-Control", "no-cache")
            val status = connection.responseCode
            if (status !in 200..299) throw java.io.IOException("HTTP $status")
            val text = connection.inputStream.use { input ->
                val out = java.io.ByteArrayOutputStream()
                val buffer = ByteArray(8192)
                var total = 0
                while (true) {
                    val n = input.read(buffer)
                    if (n < 0) break
                    total += n
                    if (total > MAX_SOURCE_BYTES) throw java.io.IOException("Превышен лимит источника")
                    out.write(buffer, 0, n)
                }
                out.toString(Charsets.UTF_8.name())
            }
            if (text.isBlank()) throw java.io.IOException("Пустой ответ")
            val decoded = decodeSubscriptionIfNeeded(text)
            val parsed = ConfigParser.parseConfigs(decoded, source.name)
            val candidates = if (source.protocol == null) parsed else parsed.ifEmpty {
                decoded.lineSequence().mapNotNull { raw ->
                    val line = raw.trim().substringBefore(" | ").trim()
                    if (line.isBlank()) null else ConfigParser.parseConfig(
                        source.protocol + "://" + line, source.name
                    )
                }.toList()
            }
            return candidates.distinctBy { it.rawConfig }
        } finally {
            connection.disconnect()
        }
    }

    private fun decodeSubscriptionIfNeeded(text: String): String {
        val schemePattern = Regex("(?im)^\\s*(vless|vmess|trojan|ss|ssr|socks|socks4|socks4a|socks5|http|https|hysteria|hysteria2|hy2|tuic|anytls|juicity|ssh|wireguard)://")
        if (schemePattern.containsMatchIn(text)) return text
        val compact = text.trim().replace("\\s".toRegex(), "")
        if (compact.length < 16 || !compact.matches(Regex("[A-Za-z0-9+/=_-]+"))) return text
        return runCatching {
            val padded = compact.replace('-', '+').replace('_', '/').let { it + "=".repeat((4 - it.length % 4) % 4) }
            String(Base64.decode(padded, Base64.DEFAULT), Charsets.UTF_8).takeIf { decoded ->
                schemePattern.containsMatchIn(decoded) || decoded.trimStart().startsWith("{") ||
                    decoded.trimStart().startsWith("[") || Regex("(?m)^\\s*proxies:").containsMatchIn(decoded)
            } ?: text
        }.getOrDefault(text)
    }


    /**
     * Probes a small, explicitly supplied IPv4 range only. This is not an internet-wide scanner:
     * the range is capped at /24 (256 addresses), port count is capped, and concurrency is bounded.
     * Use only on networks/hosts the user owns or is authorized to assess.
     */
    suspend fun scanAuthorizedRange(
        rangeInput: String,
        portsInput: String,
        onProgress: suspend (String) -> Unit
    ): EndpointScanResult = withContext(Dispatchers.IO) {
        val addresses = Ipv4RangeParser.parseMany(rangeInput)
            ?: return@withContext EndpointScanResult(emptyList(), "Укажи до 4 IPv4/CIDR или диапазонов начало-конец. Каждый диапазон — максимум 256 IP, суммарно не более 1024.")
        val ports = portsInput.split(',', ' ', ';', '\n', '\t')
            .mapNotNull { it.trim().toIntOrNull() }
            .filter { it in 1..65535 }.distinct().take(8)
        if (ports.isEmpty()) return@withContext EndpointScanResult(emptyList(), "Укажи от 1 до 8 TCP-портов")
        val tasks = addresses.flatMap { ip -> ports.map { port -> ip to port } }
        val found = java.util.concurrent.ConcurrentLinkedQueue<OpenEndpoint>()
        val completed = java.util.concurrent.atomic.AtomicInteger(0)
        val gate = Semaphore(16)
        tasks.chunked(128).forEach { chunk ->
            coroutineScope {
                chunk.map { (ip, port) -> async {
                    gate.withPermit {
                        val started = System.nanoTime()
                        val open = runCatching {
                            Socket().use { socket ->
                                socket.tcpNoDelay = true
                                socket.connect(InetSocketAddress(ip, port), 900)
                            }
                            true
                        }.getOrDefault(false)
                        val count = completed.incrementAndGet()
                        if (open) {
                            found.add(OpenEndpoint(ip, port, ((System.nanoTime() - started) / 1_000_000).toInt().coerceAtLeast(1)))
                        }
                        if (count % 12 == 0 || count == tasks.size) onProgress("Проверено $count из ${tasks.size} адресов/портов · открыто ${found.size}")
                    }
                } }.awaitAll()
            }
        }
        EndpointScanResult(found.sortedWith(compareBy<OpenEndpoint> { it.latencyMs }.thenBy { it.host }.thenBy { it.port }),
            "Завершено: ${tasks.size} проверок · открыто ${found.size} TCP-портов. Это не подтверждает наличие прокси или рабочий туннель.")
    }


    /**
     * Scans only the currently connected Wi-Fi subnet. It never scans public IP ranges.
     * Open TCP ports are reported separately from protocol-confirmed SOCKS/HTTP proxies.
     */
    suspend fun scanLocalNetwork(onProgress: suspend (String) -> Unit): EndpointScanResult = withContext(Dispatchers.IO) {
        val connectivity = context.getSystemService(Context.CONNECTIVITY_SERVICE) as android.net.ConnectivityManager
        // activeNetwork may be a VPN tunnel. Select the actual Wi-Fi network from allNetworks first.
        val wifiNetwork = connectivity.allNetworks.firstOrNull { candidate ->
            connectivity.getNetworkCapabilities(candidate)
                ?.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI) == true
        } ?: run {
            val active = connectivity.activeNetwork
            if (active != null && connectivity.getNetworkCapabilities(active)
                    ?.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI) == true) active else null
        } ?: return@withContext EndpointScanResult(
            emptyList(),
            "Wi-Fi сеть не найдена. Подключись к Wi-Fi; если VPN скрывает сеть, временно отключи VPN и повтори поиск."
        )
        val linkProperties = connectivity.getLinkProperties(wifiNetwork)
            ?: return@withContext EndpointScanResult(emptyList(), "Android не предоставил параметры Wi-Fi сети")
        val link = linkProperties.linkAddresses.firstOrNull {
            it.address is java.net.Inet4Address && !it.address.isLoopbackAddress && !it.address.isLinkLocalAddress
        } ?: return@withContext EndpointScanResult(emptyList(), "У Wi-Fi нет локального IPv4-адреса")
        val ownIp = link.address.hostAddress ?: return@withContext EndpointScanResult(emptyList(), "Не удалось прочитать IP устройства")
        val octets = ownIp.split('.').mapNotNull { it.toLongOrNull() }
        if (octets.size != 4) return@withContext EndpointScanResult(emptyList(), "Локальный IPv4-адрес некорректен")
        // Keep the scan bounded to the /24 containing this device, even on larger home/office subnets.
        val prefix = maxOf(link.prefixLength, 24)
        if (prefix > 30) return@withContext EndpointScanResult(emptyList(), "Слишком маленькая подсеть Wi-Fi: /${link.prefixLength}")
        val ownLong = octets.fold(0L) { acc, value -> (acc shl 8) or value }
        val hostBits = 32 - prefix
        val mask = (0xFFFF_FFFFL shl hostBits) and 0xFFFF_FFFFL
        val networkStart = ownLong and mask
        val broadcast = networkStart or (mask xor 0xFFFF_FFFFL)
        val addresses = (networkStart + 1 until broadcast)
            .filter { it != ownLong }
            .map { value -> listOf(24, 16, 8, 0).joinToString(".") { shift -> ((value shr shift) and 255).toString() } }
        val subnetAddress = listOf(24, 16, 8, 0)
            .joinToString(".") { shift -> ((networkStart shr shift) and 255).toString() }
        // Common proxy ports across Clash, sing-box, Squid, Privoxy, SOCKS and custom local gateways.
        // A reachable TCP port is only a candidate; protocol handshakes below decide whether it is a proxy.
        val ports = listOf(
            1080, 1081, 1085, 10808, 10809, 10880,
            3128, 3129, 3130, 4145, 4444,
            5000, 5555, 6666, 7000, 7890, 7891, 7892, 7893,
            8000, 8001, 8008, 8080, 8081, 8088, 8090, 8118, 8888, 8889,
            9000, 9050, 9080, 9090, 9150, 10080, 10888, 1180, 20170, 4145, 8388
        ).distinct()
        val tasks = addresses.flatMap { ip -> ports.map { port -> ip to port } }
        onProgress("Wi-Fi $subnetAddress/$prefix · ${addresses.size} устройств × ${ports.size} портов")
        val found = java.util.concurrent.ConcurrentLinkedQueue<OpenEndpoint>()
        val completed = java.util.concurrent.atomic.AtomicInteger(0)
        val gate = Semaphore(72)
        tasks.chunked(128).forEach { chunk ->
            coroutineScope {
                chunk.map { (ip, port) -> async {
                    gate.withPermit {
                        probeLocalEndpoint(ip, port, wifiNetwork)?.let(found::add)
                        val count = completed.incrementAndGet()
                        if (count % 100 == 0 || count == tasks.size) {
                            onProgress("Локальная сеть: проверено $count/${tasks.size} адресов и портов · найдено ${found.size}")
                        }
                    }
                } }.awaitAll()
            }
        }
        val sorted = found.sortedWith(compareBy<OpenEndpoint> { it.protocol == "TCP" }.thenBy { it.latencyMs }.thenBy { it.host }.thenBy { it.port })
        val summary = if (sorted.isEmpty()) {
            "Wi-Fi $subnetAddress/$prefix · проверено ${tasks.size} комбинаций. На устройствах локальной сети открытые прокси-порты не обнаружены. Это не поиск прокси в интернете: если нужен список внешних узлов, переключи режим на открытые источники."
        } else {
            "Wi-Fi $subnetAddress/$prefix · проверено ${tasks.size} комбинаций · найдено ${sorted.size} открытых портов. Только SOCKS5/HTTP CONNECT подтверждают тип прокси; TCP сам по себе не подтверждает прокси."
        }
        EndpointScanResult(sorted, summary)
    }

    private fun probeLocalEndpoint(host: String, port: Int, network: android.net.Network): OpenEndpoint? {
        val started = System.nanoTime()
        // Bind probes to Wi-Fi so a VPN's default route cannot swallow LAN traffic.
        val socket = network.socketFactory.createSocket()
        val tcpMs = try {
            socket.tcpNoDelay = true
            socket.connect(java.net.InetSocketAddress(host, port), 450)
            ((System.nanoTime() - started) / 1_000_000).toInt().coerceAtLeast(1)
        } catch (_: Exception) {
            runCatching { socket.close() }
            return null
        }
        try {
            socket.soTimeout = 350
            socket.getOutputStream().write(byteArrayOf(0x05, 0x01, 0x00))
            socket.getOutputStream().flush()
            val input = socket.getInputStream()
            val version = input.read()
            val method = input.read()
            // 0xFF means the server rejected every offered authentication method, not a usable SOCKS5 endpoint.
            if (version == 5 && method in 0..254) {
                return OpenEndpoint(host, port, tcpMs, "SOCKS5", if (method == 0) "SOCKS5 обнаружен · без авторизации" else "SOCKS5 обнаружен · может требоваться авторизация")
            }
        } catch (_: Exception) {
        } finally {
            runCatching { socket.close() }
        }
        val httpStatus = runCatching {
            network.socketFactory.createSocket().use { http ->
                http.connect(java.net.InetSocketAddress(host, port), 450)
                http.soTimeout = 350
                http.getOutputStream().write("CONNECT www.gstatic.com:443 HTTP/1.1\r\nHost: www.gstatic.com:443\r\nConnection: close\r\n\r\n".toByteArray(Charsets.US_ASCII))
                http.getOutputStream().flush()
                val reader = http.getInputStream().bufferedReader(Charsets.US_ASCII)
                val statusLine = reader.readLine().orEmpty()
                Regex("^HTTP/1\\.[01] ([1-5][0-9]{2})(?:\\s.*)?$").find(statusLine)?.groupValues?.get(1)
            }
        }.getOrNull()
        return when (httpStatus) {
            "200" -> OpenEndpoint(host, port, tcpMs, "HTTP", "HTTP CONNECT работает")
            "407" -> OpenEndpoint(host, port, tcpMs, "HTTP", "HTTP-прокси обнаружен · требуется авторизация")
            null -> OpenEndpoint(host, port, tcpMs, "TCP", "Открытый TCP-порт · прокси не подтверждён")
            else -> OpenEndpoint(host, port, tcpMs, "TCP", "Открытый TCP-порт · HTTP CONNECT не подтверждён (HTTP $httpStatus)")
        }
    }

    /** End-to-end protocol probe. TCP reachability is never treated as a working tunnel. */
    suspend fun check(item: ProxyItem): ProxyItem = withContext(Dispatchers.IO) {
        val checkedAt = System.currentTimeMillis()
        if (item.port !in 1..65535) return@withContext item.copy(checkStatus = "Неверный порт", latencyMs = null, checkedAt = checkedAt)
        if (!item.supportsNativeTunnelCheck) return@withContext item.copy(
            checkStatus = "Туннель не проверен: протокол ${item.protocol} пока не поддерживается нативным тестером",
            latencyMs = null, checkedAt = checkedAt
        )
        if (item.protocol.equals("VLESS", true) && VlessTcpTls.parse(item.rawConfig) == null) return@withContext item.copy(
            checkStatus = "Туннель не проверен: для VLESS требуется поддерживаемый профиль TCP + TLS",
            latencyMs = null, checkedAt = checkedAt
        )
        try {
            val targets = listOf("www.gstatic.com" to "/generate_204", "cp.cloudflare.com" to "/generate_204")
            var lastStatus: Int? = null
            var lastError: Exception? = null
            for ((targetHost, targetPath) in targets) {
                // Measure each successful URL-test independently. A failed Google attempt must
                // not be added to the Cloudflare latency shown to the user.
                val attemptStarted = System.nanoTime()
                try {
                    val status = probeHttp204(item, targetHost, 443, targetPath)
                    if (status == 204) {
                        val elapsed = ((System.nanoTime() - attemptStarted) / 1_000_000).toInt().coerceAtLeast(1)
                        val serviceStatuses = listOf(
                            "YouTube" to ("www.youtube.com" to "/generate_204"),
                            "Instagram" to ("www.instagram.com" to "/robots.txt"),
                            // Telegram's unauthenticated getMe endpoint correctly returns HTTP 401.
                            "Telegram" to ("api.telegram.org" to "/getMe")
                        ).associate { (name, target) ->
                            name to runCatching { probeHttp204(item, target.first, 443, target.second) }.getOrNull()
                        }
                        val serviceSummary = formatServiceCheckSummary(serviceStatuses)
                        return@withContext item.copy(
                            checkStatus = "Проверен через HTTPS-туннель · $serviceSummary",
                            latencyMs = elapsed,
                            checkedAt = checkedAt
                        )
                    }
                    lastStatus = status
                } catch (error: Exception) {
                    if (error is kotlinx.coroutines.CancellationException) throw error
                    lastError = error
                }
            }
            if (lastStatus != null) throw java.io.IOException("Проверка generate_204 вернула HTTP $lastStatus")
            throw lastError ?: java.io.IOException("Нет ответа от контрольных серверов")
        } catch (error: Exception) {
            if (error is kotlinx.coroutines.CancellationException) throw error
            val tcp = runCatching {
                probeSocketFactory().createSocket().use { socket -> socket.connect(InetSocketAddress(item.host, item.port), 1800) }
                true
            }.getOrDefault(false)
            val reason = error.message?.take(90)?.ifBlank { null } ?: error.javaClass.simpleName
            if (tcp) item.copy(checkStatus = "TCP доступен · HTTPS-туннель не подтверждён: $reason", latencyMs = null, checkedAt = checkedAt)
            else item.copy(checkStatus = "Проверка не пройдена: $reason", latencyMs = null, checkedAt = checkedAt)
        }
    }

    /**
     * Bind every candidate probe to a real underlying network. Otherwise Android can route
     * the scanner's connection through an already-running HAPP VPN and falsely verify a proxy
     * using the user's existing tunnel instead of the candidate being tested.
     */
    private fun probeSocketFactory(): SocketFactory {
        val connectivity = context.getSystemService(Context.CONNECTIVITY_SERVICE) as android.net.ConnectivityManager
        val eligible = connectivity.allNetworks.mapNotNull { network ->
            val capabilities = connectivity.getNetworkCapabilities(network) ?: return@mapNotNull null
            val wifi = capabilities.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI)
            val cellular = capabilities.hasTransport(android.net.NetworkCapabilities.TRANSPORT_CELLULAR)
            val ethernet = capabilities.hasTransport(android.net.NetworkCapabilities.TRANSPORT_ETHERNET)
            val isVpn = capabilities.hasTransport(android.net.NetworkCapabilities.TRANSPORT_VPN)
            val hasInternet = capabilities.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET)
            if (isEligibleProxyProbeNetwork(hasInternet, isVpn, wifi, cellular, ethernet)) network else null
        }
        val preferred = eligible.firstOrNull { network ->
            connectivity.getNetworkCapabilities(network)
                ?.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI) == true
        } ?: eligible.firstOrNull()
            ?: throw java.io.IOException("Не найдена физическая сеть для независимой проверки прокси")
        return preferred.socketFactory
    }

    private fun probeHttp204(item: ProxyItem, targetHost: String, targetPort: Int, targetPath: String): Int {
        val credentials = parseProxyCredentials(item.rawConfig)
        val user = credentials?.first
        val pass = credentials?.second
        val socketFactory = probeSocketFactory()
        val socket = socketFactory.createSocket()
        socket.tcpNoDelay = true
        socket.soTimeout = 5500
        socket.connect(InetSocketAddress(item.host, item.port), 4500)
        var tunnel: java.net.Socket = socket
        try {
            when (item.protocol.uppercase(Locale.ROOT)) {
                "SOCKS5" -> {
                    val out = socket.getOutputStream()
                    val input = socket.getInputStream()
                    out.write(if (user != null) byteArrayOf(5, 2, 0, 2) else byteArrayOf(5, 1, 0)); out.flush()
                    if (input.read() != 5) throw java.io.IOException("Некорректный SOCKS5 handshake")
                    when (input.read()) {
                        0 -> Unit
                        2 -> {
                            if (user == null) throw java.io.IOException("SOCKS5 требует логин и пароль")
                            val u = user.toByteArray(Charsets.UTF_8); val p = (pass ?: "").toByteArray(Charsets.UTF_8)
                            if (u.size > 255 || p.size > 255) throw java.io.IOException("Слишком длинные данные авторизации")
                            out.write(byteArrayOf(1, u.size.toByte()) + u + byteArrayOf(p.size.toByte()) + p); out.flush()
                            if (input.read() != 1 || input.read() != 0) throw java.io.IOException("SOCKS5: ошибка авторизации")
                        }
                        255 -> throw java.io.IOException("SOCKS5 отклонил методы авторизации")
                        else -> throw java.io.IOException("SOCKS5 выбрал неизвестный метод")
                    }
                    val host = targetHost.toByteArray(Charsets.US_ASCII)
                    out.write(byteArrayOf(5, 1, 0, 3, host.size.toByte()) + host + byteArrayOf((targetPort shr 8).toByte(), targetPort.toByte())); out.flush()
                    if (input.read() != 5) throw java.io.IOException("SOCKS5 CONNECT не принят")
                    val reply = input.read()
                    if (reply != 0) throw java.io.IOException("SOCKS5 CONNECT отказал: $reply")
                    if (input.read() < 0) throw java.io.IOException("Оборван SOCKS5 ответ")
                    when (input.read()) {
                        1 -> readExact(input, 4)
                        3 -> { val n = input.read(); if (n < 0) throw java.io.IOException("Оборван SOCKS5 адрес"); readExact(input, n) }
                        4 -> readExact(input, 16)
                        else -> throw java.io.IOException("Неизвестный SOCKS5 адрес")
                    }
                    if (input.read() < 0 || input.read() < 0) throw java.io.IOException("Оборван SOCKS5 порт")
                }
                "SOCKS4" -> {
                    val out = socket.getOutputStream(); val input = socket.getInputStream()
                    val host = targetHost.toByteArray(Charsets.US_ASCII)
                    out.write(byteArrayOf(4, 1, (targetPort shr 8).toByte(), targetPort.toByte(), 0, 0, 0, 1, 0) + host + byteArrayOf(0)); out.flush()
                    val response = readExact(input, 8)
                    if (response.size != 8 || (response[1].toInt() and 0xff) != 90) throw java.io.IOException("SOCKS4a CONNECT отказал")
                }
                "VLESS" -> {
                    tunnel = VlessTcpTls.openTunnel(item.rawConfig, item.host, item.port, targetHost, targetPort, socketFactory)
                }
                "HTTP", "HTTPS" -> {
                    if (item.protocol.equals("HTTPS", true)) {
                        val ssl = (javax.net.ssl.SSLSocketFactory.getDefault() as javax.net.ssl.SSLSocketFactory).createSocket(socket, item.host, item.port, true) as javax.net.ssl.SSLSocket
                        ssl.soTimeout = 5500
                        val proxyTlsParameters = ssl.sslParameters
                        proxyTlsParameters.endpointIdentificationAlgorithm = "HTTPS"
                        ssl.sslParameters = proxyTlsParameters
                        ssl.startHandshake()
                        tunnel = ssl
                    }
                    val auth = if (user != null) {
                        val raw = "$user:${pass ?: ""}".toByteArray(Charsets.UTF_8)
                        "Proxy-Authorization: Basic " + android.util.Base64.encodeToString(raw, android.util.Base64.NO_WRAP) + "\r\n"
                    } else ""
                    val request = "CONNECT $targetHost:$targetPort HTTP/1.1\r\nHost: $targetHost:$targetPort\r\n${auth}Proxy-Connection: keep-alive\r\n\r\n"
                    tunnel.getOutputStream().write(request.toByteArray(Charsets.US_ASCII)); tunnel.getOutputStream().flush()
                    val headers = readHttpHeaders(tunnel.getInputStream())
                    val status = Regex("^HTTP/1\\.[01] ([0-9]{3})").find(headers.lineSequence().firstOrNull().orEmpty())?.groupValues?.get(1)?.toIntOrNull()
                        ?: throw java.io.IOException("Некорректный ответ HTTP proxy")
                    if (status != 200) throw java.io.IOException("HTTP CONNECT отказал: $status")
                }
                else -> throw java.io.IOException("Протокол ${item.protocol} пока не поддерживается для проверки туннеля")
            }
            val tls = (javax.net.ssl.SSLSocketFactory.getDefault() as javax.net.ssl.SSLSocketFactory).createSocket(tunnel, targetHost, targetPort, true) as javax.net.ssl.SSLSocket
            tls.soTimeout = 5500
            val parameters = tls.sslParameters
            parameters.endpointIdentificationAlgorithm = "HTTPS"
            tls.sslParameters = parameters
            tls.startHandshake()
            tls.getOutputStream().write("GET $targetPath HTTP/1.1\r\nHost: $targetHost\r\nConnection: close\r\nCache-Control: no-cache\r\nUser-Agent: HAPP-Proxy-Finder/2.0\r\n\r\n".toByteArray(Charsets.US_ASCII))
            tls.getOutputStream().flush()
            val statusLine = tls.getInputStream().bufferedReader(Charsets.US_ASCII).readLine().orEmpty()
            tls.close()
            return Regex("^HTTP/1\\.[01] 204(?:\\s|$)").containsMatchIn(statusLine).let { if (it) 204 else Regex("^HTTP/1\\.[01] ([0-9]{3})").find(statusLine)?.groupValues?.get(1)?.toIntOrNull() ?: throw java.io.IOException("Некорректный ответ целевого сервера") }
        } finally {
            runCatching { tunnel.close() }
            if (tunnel !== socket) runCatching { socket.close() }
        }
    }

    private fun readExact(input: java.io.InputStream, count: Int): ByteArray {
        val result = ByteArray(count)
        var offset = 0
        while (offset < count) {
            val read = input.read(result, offset, count - offset)
            if (read < 0) throw java.io.IOException("Прокси оборвал handshake")
            offset += read
        }
        return result
    }

    private fun readHttpHeaders(input: java.io.InputStream): String {
        val out = java.io.ByteArrayOutputStream()
        var matched = 0
        while (out.size() < 16_384) {
            val value = input.read()
            if (value < 0) break
            out.write(value)
            matched = when {
                matched == 0 && value == 13 -> 1
                matched == 1 && value == 10 -> 2
                matched == 2 && value == 13 -> 3
                matched == 3 && value == 10 -> 4
                value == 13 -> 1
                else -> 0
            }
            if (matched == 4) return out.toString(Charsets.US_ASCII.name())
        }
        throw java.io.IOException("HTTP proxy не вернул полные заголовки")
    }

    /** Checks the complete supplied set with bounded coroutine creation and bounded concurrency. */
    suspend fun checkBatch(items: List<ProxyItem>, onResult: suspend (ProxyItem) -> Unit): List<ProxyItem> = coroutineScope {
        val completed = ArrayList<ProxyItem>(items.size)
        items.chunked(128).forEach { chunk ->
            val gate = Semaphore(8)
            val results = coroutineScope {
                chunk.map { item -> async {
                    gate.withPermit { check(item).also { onResult(it) } }
                } }.awaitAll()
            }
            completed.addAll(results)
        }
        completed
    }

    /**
     * Resolves the public IP behind each proxy endpoint before querying GeoIP.
     * Hostnames are DNS-resolved; IPv4 and IPv6 literals are supported. Private,
     * loopback and link-local addresses are deliberately never sent to GeoIP APIs.
     */
    suspend fun resolveCountries(items: List<ProxyItem>, onResolved: suspend (ProxyItem) -> Unit): List<ProxyItem> = withContext(Dispatchers.IO) {
        val cached = runCatching {
            val json = JSONObject(prefs.getString("geo_cache", "{}"))
            buildMap<String, Triple<String, String, String>> {
                json.keys().forEach { host ->
                    val value = json.optJSONObject(host) ?: return@forEach
                    val country = value.optString("country")
                    if (country.isNotBlank() && country != "null") {
                        put(host, Triple(country, value.optString("code").takeUnless { it == "null" }.orEmpty(),
                            value.optString("city").takeUnless { it == "null" }.orEmpty()))
                    }
                }
            }
        }.getOrDefault(emptyMap())

        // Do not cap the whole run at 120 entries: large scans must eventually
        // resolve every unique endpoint. Concurrency is bounded to protect APIs.
        val candidates = items.asSequence()
            .filter { it.city.isBlank() && it.host.isNotBlank() }
            .distinctBy { it.host.lowercase(Locale.ROOT) }
            .filter { cached[it.host]?.third.isNullOrBlank() }
            .toList()
        val updated = java.util.concurrent.ConcurrentHashMap<String, Triple<String, String, String>>()
        val gate = Semaphore(5)

        suspend fun lookupGeo(ip: String): Triple<String, String, String>? {
            fun request(url: String, parse: (JSONObject) -> Triple<String, String, String>?): Triple<String, String, String>? {
                val connection = URL(url).openConnection() as? java.net.HttpURLConnection ?: return null
                return try {
                    connection.connectTimeout = 3500
                    connection.readTimeout = 4500
                    connection.instanceFollowRedirects = true
                    connection.useCaches = false
                    connection.setRequestProperty("User-Agent", "PROXY-INTELLIGENCE-X/2.1 (Android)")
                    val status = connection.responseCode
                    if (status !in 200..299) return null
                    val body = connection.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText().take(16_384) }
                    parse(JSONObject(body))
                } finally {
                    connection.disconnect()
                }
            }

            val encodedIp = java.net.URLEncoder.encode(ip, "UTF-8")
            // Query four independent GeoIP providers concurrently, then combine their answers.
            val providerResults = coroutineScope {
                listOf(
                    async {
                        request("https://ipwho.is/$encodedIp?fields=success,country,country_code,city") { json ->
                            if (!json.optBoolean("success")) return@request null
                            val country = json.optString("country").takeUnless { it.isBlank() || it == "null" }.orEmpty()
                            if (country.isBlank()) return@request null
                            Triple(country,
                                json.optString("country_code").takeUnless { it.isBlank() || it == "null" }?.uppercase(Locale.ROOT).orEmpty(),
                                json.optString("city").takeUnless { it == "null" }.orEmpty())
                        }
                    },
                    async {
                        request("https://ipapi.co/$encodedIp/json/") { json ->
                            val country = json.optString("country_name").takeUnless { it.isBlank() || it == "null" }.orEmpty()
                            if (country.isBlank() || json.has("error") && json.optBoolean("error")) return@request null
                            Triple(country,
                                json.optString("country_code").takeUnless { it.isBlank() || it == "null" }?.uppercase(Locale.ROOT).orEmpty(),
                                json.optString("city").takeUnless { it == "null" }.orEmpty())
                        }
                    },
                    async {
                        request("https://ipinfo.io/$encodedIp/json") { json ->
                            val code = json.optString("country").takeUnless { it.isBlank() || it == "null" }?.uppercase(Locale.ROOT).orEmpty()
                            if (code.length != 2) return@request null
                            val country = Locale("", code).getDisplayCountry(Locale.getDefault()).ifBlank { code }
                            Triple(country, code, json.optString("city").takeUnless { it == "null" }.orEmpty())
                        }
                    },
                    async {
                        request("https://ipconfig.is/json/$encodedIp") { json ->
                            val country = json.optString("country_name").takeUnless { it.isBlank() || it == "null" }.orEmpty()
                            if (country.isBlank()) return@request null
                            Triple(country,
                                json.optString("country_code").takeUnless { it.isBlank() || it == "null" }?.uppercase(Locale.ROOT).orEmpty(),
                                json.optString("city").takeUnless { it == "null" }.orEmpty())
                        }
                    }
                ).awaitAll()
            }
            return mergeGeoProviderResults(providerResults)
        }

        coroutineScope {
            candidates.map { item -> async {
                gate.withPermit {
                    val publicIp = resolvePublicEndpointIp(item.host) ?: return@withPermit
                    val geo = runCatching { lookupGeo(publicIp) }.getOrNull()
                    if (geo != null) {
                        updated[item.host] = geo
                        onResolved(item.copy(country = item.country.ifBlank { geo.first },
                            countryCode = item.countryCode.ifBlank { geo.second }, city = item.city.ifBlank { geo.third }))
                    }
                }
            } }.awaitAll()
        }

        val allGeo = cached + updated
        val cacheJson = JSONObject()
        allGeo.forEach { (host, value) ->
            cacheJson.put(host, JSONObject().put("country", value.first).put("code", value.second).put("city", value.third))
        }
        prefs.edit().putString("geo_cache", cacheJson.toString()).apply()

        val resolved = items.map { item ->
            val geo = allGeo[item.host] ?: return@map item
            item.copy(country = item.country.ifBlank { geo.first },
                countryCode = item.countryCode.ifBlank { geo.second }, city = item.city.ifBlank { geo.third })
        }
        resolved
    }

    /** Returns a globally routable IP literal for a proxy host, resolving DNS when needed. */
    private fun resolvePublicEndpointIp(host: String): String? {
        val clean = host.trim().removePrefix("[").removeSuffix("]").substringBefore('%')
        if (clean.isBlank() || clean.length > 253) return null
        val addresses = runCatching {
            when {
                clean.contains(':') -> listOf(java.net.InetAddress.getByName(clean)) // IPv6 literal only
                isIpv4(clean) -> listOf(java.net.InetAddress.getByName(clean))
                isResolvableHostname(clean) -> java.net.InetAddress.getAllByName(clean).toList()
                else -> emptyList()
            }
        }.getOrDefault(emptyList())
        return addresses.firstOrNull { address ->
            val value = address.hostAddress.substringBefore('%')
            !address.isAnyLocalAddress && !address.isLoopbackAddress && !address.isLinkLocalAddress &&
                !address.isSiteLocalAddress && !address.isMulticastAddress &&
                if (address is java.net.Inet4Address) isIpv4(value)
                else {
                    val bytes = address.address
                    // Exclude IPv6 unique-local (fc00::/7), link-local and documentation ranges.
                    val first = bytes.firstOrNull()?.toInt()?.and(0xFF) ?: 0
                    first != 0xFC && first != 0xFD && !(first == 0x20 && (bytes.getOrNull(1)?.toInt()?.and(0xFF) == 0x01) &&
                        (bytes.getOrNull(2)?.toInt()?.and(0xFF) == 0x0D) &&
                        (bytes.getOrNull(3)?.toInt()?.and(0xFF) == 0xB8))
                }
        }?.hostAddress?.substringBefore('%')
    }

    private fun isIpv4(host: String): Boolean {
        val parts = host.split('.')
        if (parts.size != 4) return false
        val octets = parts.map { it.toIntOrNull() ?: return false }
        if (octets.any { it !in 0..255 }) return false
        if (octets[0] == 0 || octets[0] == 10 || octets[0] == 127 || octets[0] >= 224) return false
        if (octets[0] == 169 && octets[1] == 254) return false
        if (octets[0] == 172 && octets[1] in 16..31) return false
        if (octets[0] == 192 && octets[1] == 168) return false
        if (octets[0] == 100 && octets[1] in 64..127) return false
        return true
    }

    private fun isResolvableHostname(host: String): Boolean {
        if (host.length !in 4..253 || !host.contains('.') || !host.any { it.isLetter() }) return false
        if (host.endsWith(".local", ignoreCase = true)) return false
        return host.split('.').all { label ->
            label.length in 1..63 &&
                label.first().isLetterOrDigit() && label.last().isLetterOrDigit() &&
                label.all { it.isLetterOrDigit() || it == '-' }
        }
    }

    fun loadFavorites(): Set<String> = prefs.getStringSet("favorites", emptySet())?.toSet() ?: emptySet()
    fun saveFavorites(ids: Set<String>) { prefs.edit().putStringSet("favorites", ids).apply() }

    /** Upserts records into SQLite; scanning another protocol never deletes previous results. */
    fun saveSnapshot(items: List<ProxyItem>) {
        store.upsert(items)
    }

    fun loadSnapshot(limit: Int = 1000): List<ProxyItem> {
        migrateLegacySnapshot()
        return store.readLatest(limit)
    }

    /** Full database counts; the UI cache limit never changes these totals. */
    fun snapshotStats(): Pair<Int, Int> {
        migrateLegacySnapshot()
        return store.stats()
    }

    /** Writes every verified unique row directly from SQLite without materializing the export in memory. */
    fun exportVerifiedJson(output: java.io.OutputStream): Int {
        migrateLegacySnapshot()
        return store.writeVerifiedJson(output)
    }

    /** Full verified-only export query; unverified rows never enter the export flow. */
    fun loadVerifiedSnapshot(): List<ProxyItem> {
        migrateLegacySnapshot()
        return store.readVerified()
    }

    private fun migrateLegacySnapshot() {
        if (store.count() > 0) return
        val legacy = runCatching {
            val arr = JSONArray(prefs.getString("snapshot", "[]"))
            (0 until arr.length()).mapNotNull { i ->
                val o = arr.getJSONObject(i)
                ProxyItem(
                    id = o.getString("id"), host = o.getString("host"), port = o.getInt("port"), protocol = o.getString("protocol"),
                    source = o.getString("source"), rawConfig = o.getString("rawConfig"), checkStatus = o.optString("status", "Не проверен"),
                    latencyMs = o.optInt("latency", -1).takeIf { it >= 0 }, favorite = o.optBoolean("favorite"),
                    checkedAt = o.optLong("checked").takeIf { it > 0 }, title = o.optString("title"),
                    country = o.optString("country"), countryCode = o.optString("countryCode"), city = o.optString("city")
                )
            }
        }.getOrDefault(emptyList())
        if (legacy.isNotEmpty()) store.upsert(legacy)
        prefs.edit().remove("snapshot").apply()
    }

    private data class Source(val name: String, val url: String, val protocol: String? = null)

    companion object {
        private const val SPEED_TEST_URL = "https://www.gstatic.com/generate_204"
        private const val MAX_SOURCE_BYTES = 8_000_000
    }
}



/** Unbounded-by-arbitrary-row-count local result store. SQLite persists incrementally and deduplicates by raw config. */
private class ProxyStore(context: Context) : SQLiteOpenHelper(context, "proxy_results.db", null, 2) {
    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("""
            CREATE TABLE proxy_results (
                id TEXT PRIMARY KEY NOT NULL,
                host TEXT NOT NULL,
                port INTEGER NOT NULL,
                protocol TEXT NOT NULL,
                source TEXT NOT NULL,
                raw_config TEXT NOT NULL UNIQUE,
                status TEXT NOT NULL,
                latency INTEGER,
                favorite INTEGER NOT NULL,
                checked_at INTEGER,
                title TEXT NOT NULL,
                country TEXT NOT NULL,
                country_code TEXT NOT NULL,
                city TEXT NOT NULL DEFAULT ''
            )
        """.trimIndent())
        db.execSQL("CREATE INDEX idx_proxy_protocol ON proxy_results(protocol)")
        db.execSQL("CREATE INDEX idx_proxy_host ON proxy_results(host)")
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 2) db.execSQL("ALTER TABLE proxy_results ADD COLUMN city TEXT NOT NULL DEFAULT ''")
    }

    fun count(): Int = readableDatabase.rawQuery("SELECT COUNT(*) FROM proxy_results", null).use {
        if (it.moveToFirst()) it.getInt(0) else 0
    }

    fun stats(): Pair<Int, Int> = readableDatabase.rawQuery(
        "SELECT COUNT(*), SUM(CASE WHEN (status LIKE 'Проверен через %HTTP 204%' OR status LIKE 'Проверен через generate_204%') AND latency IS NOT NULL AND checked_at IS NOT NULL AND raw_config <> '' THEN 1 ELSE 0 END) FROM proxy_results",
        null
    ).use { cursor ->
        if (cursor.moveToFirst()) cursor.getInt(0) to cursor.getInt(1) else 0 to 0
    }

    /** Streams the complete verified-only export from a SQLite cursor. */
    /** Writes a standard Hiddify/sing-box profile. Unverified and unsupported rows are excluded. */
    fun writeVerifiedJson(output: java.io.OutputStream): Int {
        val exportable = readVerified().mapNotNull { item -> singBoxOutboundForVerified(item)?.let { item to it } }
        if (exportable.isEmpty()) throw IllegalStateException("Нет проверенных туннелей, поддерживаемых Hiddify/sing-box")
        val root = JSONObject()
            .put("\$schema", "https://sing-box.sagernet.org/schema.json")
            .put("log", JSONObject().put("level", "warn"))
            .put("outbounds", JSONArray(exportable.map { it.second }))
            .put("route", JSONObject().put("final", exportable.first().second.getString("tag")))
        output.writer(Charsets.UTF_8).use { it.write(root.toString(2)) }
        return exportable.size
    }

    fun upsert(items: List<ProxyItem>) {
        if (items.isEmpty()) return
        val db = writableDatabase
        db.beginTransaction()
        try {
            items.forEach { item ->
                val values = ContentValues().apply {
                    put("id", item.id); put("host", item.host); put("port", item.port); put("protocol", item.protocol)
                    put("source", item.source); put("raw_config", item.rawConfig); put("status", item.checkStatus)
                    if (item.latencyMs == null) putNull("latency") else put("latency", item.latencyMs)
                    put("favorite", if (item.favorite) 1 else 0)
                    if (item.checkedAt == null) putNull("checked_at") else put("checked_at", item.checkedAt)
                    put("title", item.title); put("country", item.country); put("country_code", item.countryCode); put("city", item.city)
                }
                db.insertWithOnConflict("proxy_results", null, values, SQLiteDatabase.CONFLICT_REPLACE)
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    private fun readQuery(sql: String, args: Array<String>? = null): List<ProxyItem> = readableDatabase.rawQuery(sql, args).use { cursor ->
        buildList {
            while (cursor.moveToNext()) {
                fun string(name: String) = cursor.getString(cursor.getColumnIndexOrThrow(name)) ?: ""
                fun nullableLong(name: String): Long? {
                    val index = cursor.getColumnIndexOrThrow(name)
                    return if (cursor.isNull(index)) null else cursor.getLong(index)
                }
                val latency = nullableLong("latency")?.toInt()
                add(ProxyItem(
                    id = string("id"), host = string("host"), port = cursor.getInt(cursor.getColumnIndexOrThrow("port")),
                    protocol = string("protocol"), source = string("source"), rawConfig = string("raw_config"),
                    checkStatus = string("status"), latencyMs = latency,
                    favorite = cursor.getInt(cursor.getColumnIndexOrThrow("favorite")) != 0,
                    checkedAt = nullableLong("checked_at"), title = string("title"),
                    country = string("country"), countryCode = string("country_code"), city = string("city")
                ))
            }
        }
    }

    fun readLatest(limit: Int): List<ProxyItem> = readQuery(
        "SELECT id,host,port,protocol,source,raw_config,status,latency,favorite,checked_at,title,country,country_code,city FROM proxy_results ORDER BY rowid DESC LIMIT ?",
        arrayOf(limit.coerceIn(1, 5000).toString())
    )

    fun readVerified(): List<ProxyItem> = readQuery(
        "SELECT id,host,port,protocol,source,raw_config,status,latency,favorite,checked_at,title,country,country_code,city FROM proxy_results WHERE (status LIKE 'Проверен через %HTTP 204%' OR status LIKE 'Проверен через generate_204%') AND latency IS NOT NULL AND checked_at IS NOT NULL AND raw_config <> '' ORDER BY latency ASC, rowid DESC"
    )
}

internal object ConfigParser {
    private val schemeRegex = Regex("^(vless|vmess|trojan|ss|ssr|socks|socks4|socks4a|socks5|http|https|hysteria|hysteria2|hy2|tuic|anytls|juicity|ssh|wireguard)://", RegexOption.IGNORE_CASE)

    fun parseConfig(rawLine: String, sourceName: String = "Источник"): ProxyItem? {
        val line = rawLine.trim().removePrefix("\uFEFF")
        if (line.isBlank() || line.startsWith("#") || line.startsWith("//")) return null
        val match = schemeRegex.find(line) ?: return parseStructuredNode(line, sourceName)
        val scheme = match.groupValues[1].lowercase(Locale.ROOT)
        val protocol = when (scheme) {
            "hy2", "hysteria2" -> "Hysteria2"
            "hysteria" -> "Hysteria"
            "tuic" -> "TUIC"
            "ss" -> "Shadowsocks"
            "ssr" -> "ShadowsocksR"
            "socks", "socks5" -> "SOCKS5"
            "socks4", "socks4a" -> "SOCKS4"
            "http" -> "HTTP"
            "https" -> "HTTPS"
            "anytls" -> "AnyTLS"
            "juicity" -> "Juicity"
            "wireguard" -> "WireGuard"
            else -> scheme.uppercase(Locale.ROOT)
        }
        val endpoint = runCatching {
            when (scheme) {
                "vmess" -> {
                    // VMess uses URL-safe Base64 in the wild; decode it with the same
                    // RFC 4648 normalizer used by the other proxy URI parsers.
                    val payload = line.substringAfter("://").substringBefore('#').substringBefore('?').trim()
                    val decoded = decodeBase64Utf8(payload) ?: return null
                    val json = JSONObject(decoded)
                    val address = json.optString("add").trim()
                    val portValue = json.opt("port")
                    val vmessPort = when (portValue) {
                        is Number -> portValue.toInt()
                        else -> portValue?.toString()?.toIntOrNull()
                    }
                    address to vmessPort
                }
                "ss" -> parseShadowsocksEndpoint(line.substringAfter("://"))
                "ssr" -> parseShadowsocksREndpoint(line.substringAfter("://"))
                "socks", "socks5", "socks4", "socks4a" -> parseSocksEndpoint(line.substringAfter("://"))
                else -> {
                    val uri = URI(line)
                    val host = uri.host ?: run {
                        val authority = line.substringAfter("://").substringBefore('/').substringBefore('?').substringBefore('#').substringAfterLast('@')
                        authority.substringBeforeLast(':').removePrefix("[").removeSuffix("]")
                    }
                    val port = if (uri.port > 0) uri.port else {
                        val authority = line.substringAfter("://").substringBefore('/').substringBefore('?').substringBefore('#').substringAfterLast('@')
                        authority.substringAfterLast(':').toIntOrNull() ?: when (scheme) {
                            "http" -> 80
                            "https", "hysteria", "hysteria2", "hy2", "tuic", "anytls", "juicity" -> 443
                            "ssh" -> 22
                            else -> -1
                        }
                    }
                    host to port
                }
            }
        }.getOrNull() ?: return null
        val host = endpoint.first.trim().removePrefix("[").removeSuffix("]")
        val port = endpoint.second ?: -1
        if (host.isBlank() || port !in 1..65535 || !isValidEndpointHost(host)) return null
        val title = runCatching { line.substringAfter('#', "").substringBefore('?').let { java.net.URLDecoder.decode(it, "UTF-8") } }.getOrDefault("")
        val countryInfo = parseCountryFromTitle(title)
        return ProxyItem(
            id = stableId(line), host = host, port = port, protocol = protocol,
            source = "Сеть · " + sourceName, rawConfig = line, title = title.take(48),
            checkStatus = "Не проверен", country = countryInfo.first, countryCode = countryInfo.second
        )
    }


    private fun isValidEndpointHost(host: String): Boolean {
        val value = host.trim()
        if (value.isEmpty() || value.length > 253 ||
            value.any { it.isWhitespace() || it.isISOControl() || it in "/?#@\\\\" }) return false

        if (value.matches(Regex("[0-9.]+"))) {
            val octets = value.split('.')
            return octets.size == 4 && octets.all { part ->
                part.isNotEmpty() && part.length <= 3 && part.toIntOrNull()?.let { it in 0..255 } == true
            }
        }

        if (value.contains(':')) {
            if (!value.matches(Regex("[0-9A-Fa-f:.]+"))) return false
            return runCatching { java.net.InetAddress.getByName(value) is java.net.Inet6Address }.getOrDefault(false)
        }

        return runCatching {
            val ascii = java.net.IDN.toASCII(value.removeSuffix("."), java.net.IDN.USE_STD3_ASCII_RULES)
            ascii.isNotEmpty() && ascii.length <= 253 && ascii.split('.').all { label ->
                label.isNotEmpty() && label.length <= 63 &&
                    label.first().isLetterOrDigit() && label.last().isLetterOrDigit() &&
                    label.all { it.isLetterOrDigit() || it == '-' }
            }
        }.getOrDefault(false)
    }

    /** Parses URI subscriptions, sing-box JSON profiles and Clash YAML proxy lists. */
    fun parseConfigs(rawText: String, sourceName: String = "Импорт"): List<ProxyItem> {
        val text = rawText.trim().removePrefix("\uFEFF")
        if (text.isBlank()) return emptyList()

        // WireGuard and AmneziaWG share the standard peer Endpoint field in INI profiles.
        if (text.contains("[Peer]", ignoreCase = true)) {
            val endpoint = Regex("(?im)^\\s*Endpoint\\s*=\\s*(\\[[^]]+]|[^\\s:]+):(\\d+)\\s*$").find(text)
            if (endpoint != null) {
                val host = endpoint.groupValues[1].removePrefix("[").removeSuffix("]")
                val port = endpoint.groupValues[2].toIntOrNull() ?: -1
                if (host.isNotBlank() && port in 1..65535 && isValidEndpointHost(host)) {
                    val title = Regex("(?m)^#\\s*(.+)$").find(text)?.groupValues?.get(1).orEmpty()
                    val countryInfo = parseCountryFromTitle(title)
                    return listOf(ProxyItem(
                        id = stableId(text), host = host, port = port, protocol = "WireGuard",
                        source = "Импорт · $sourceName", rawConfig = text, title = title.take(48),
                        country = countryInfo.first, countryCode = countryInfo.second
                    ))
                }
            }
        }

        val jsonNodes = runCatching {
            when {
                text.startsWith("[") -> JSONArray(text).let { array ->
                    (0 until array.length()).mapNotNull { array.optJSONObject(it) }
                }
                text.startsWith("{") -> {
                    val root = JSONObject(text)
                    val nodes = root.optJSONArray("outbounds") ?: root.optJSONArray("proxies")
                    if (nodes != null) (0 until nodes.length()).mapNotNull { nodes.optJSONObject(it) }
                    else listOf(root)
                }
                else -> emptyList()
            }
        }.getOrDefault(emptyList())
        if (jsonNodes.isNotEmpty()) {
            return jsonNodes.mapNotNull { node -> parseStructuredNode(node.toString(), sourceName) }
                .distinctBy { it.rawConfig }
        }

        // Clash YAML: collect each list item and extract only endpoint metadata.
        if (text.lineSequence().any { it.trim() == "proxies:" }) {
            val result = mutableListOf<ProxyItem>()
            var block = mutableListOf<String>()
            fun flush() {
                if (block.isEmpty()) return
                val values = JSONObject()
                block.forEach { line ->
                    val match = Regex("""^\s*(name|tag|type|server|port|server_port)\s*:\s*(.*?)\s*$""").find(line) ?: return@forEach
                    val value = match.groupValues[2].trim().removeSurrounding("\"").removeSurrounding("'").substringBefore(" #").trim()
                    val key = if (match.groupValues[1] == "port") "server_port" else match.groupValues[1]
                    values.put(key, value)
                }
                parseStructuredNode(values.toString(), sourceName)?.let(result::add)
                block = mutableListOf()
            }
            text.lineSequence().forEach { line ->
                if (line.trimStart().startsWith("- ")) {
                    flush()
                    block.add(line.trimStart().removePrefix("- "))
                } else if (block.isNotEmpty()) block.add(line)
            }
            flush()
            if (result.isNotEmpty()) return result.distinctBy { it.rawConfig }
        }

        return text.lineSequence().mapNotNull { raw ->
            val line = raw.trim().removePrefix("\uFEFF").substringBefore(" | ").trim()
            if (line.isBlank()) null else parseConfig(line, sourceName)
        }.distinctBy { it.rawConfig }.toList()
    }

    /**
     * Reads a single Clash/sing-box style JSON proxy object. Full profile documents
     * containing multiple outbounds are intentionally not guessed as one proxy.
     */
    private fun parseStructuredNode(line: String, sourceName: String): ProxyItem? {
        if (!line.startsWith("{")) return null
        val json = runCatching { JSONObject(line) }.getOrNull() ?: return null
        val type = json.optString("type").ifBlank { json.optString("protocol") }.lowercase(Locale.ROOT)
        val protocol = when (type) {
            "socks", "socks5" -> "SOCKS5"
            "socks4", "socks4a" -> "SOCKS4"
            "shadowsocks", "ss" -> "Shadowsocks"
            "shadowsocksr", "ssr" -> "ShadowsocksR"
            "hysteria2", "hy2" -> "Hysteria2"
            "hysteria" -> "Hysteria"
            "wireguard" -> "WireGuard"
            "anytls" -> "AnyTLS"
            "http", "https", "vless", "vmess", "trojan", "tuic", "ssh", "juicity" -> type.uppercase(Locale.ROOT)
            else -> return null
        }
        val endpoint = json.optString("server").ifBlank { json.optString("address").ifBlank { json.optString("add") } }
            .trim().removePrefix("[").removeSuffix("]")
        val endpointPort = json.optInt("server_port", json.optInt("port", -1))
        if (endpoint.isBlank() || endpointPort !in 1..65535 || !isValidEndpointHost(endpoint)) return null
        val title = json.optString("tag").ifBlank { json.optString("name") }
        val countryInfo = parseCountryFromTitle(title)
        return ProxyItem(
            id = stableId(line), host = endpoint, port = endpointPort, protocol = protocol,
            source = "Импорт · $sourceName", rawConfig = line, title = title.take(48),
            country = countryInfo.first, countryCode = countryInfo.second
        )
    }
    private fun parseCountryFromTitle(title: String): Pair<String, String> {
        val points = title.codePoints().toArray()
        for (i in 0 until (points.size - 1).coerceAtLeast(0)) {
            val first = points[i]
            val second = points[i + 1]
            if (first in 0x1F1E6..0x1F1FF && second in 0x1F1E6..0x1F1FF) {
                val code = ('A'.code + first - 0x1F1E6).toChar().toString() + ('A'.code + second - 0x1F1E6).toChar()
                if (code in isoCodes) return countryName(code) to code
            }
        }

        bracketCountryRegex.find(title)?.let { match ->
            val code = (match.groupValues[1].ifBlank { match.groupValues[2] }).uppercase(Locale.ROOT)
            if (code in isoCodes) return countryName(code) to code
        }

        val normalized = normalizeCountryText(title)
        val paddedTitle = " $normalized "
        for ((name, code) in countryNameEntries) {
            if (paddedTitle.contains(" $name ")) return countryName(code) to code
        }

        // Feeds commonly use codes like US-NYC, DE | Frankfurt or lowercase us-nyc.
        bareCountryCodeRegex.findAll(title).forEach { match ->
            val code = match.groupValues[1].uppercase(Locale.ROOT)
            if (code in isoCodes) return countryName(code) to code
        }
        return "" to ""
    }

    private fun normalizeCountryText(value: String): String = value.lowercase(Locale.ROOT)
        .replace('_', ' ').replace('-', ' ')
        .replace(countryPunctuationRegex, " ")
        .replace(countryWhitespaceRegex, " ").trim()

    private val isoCodes = Locale.getISOCountries().toSet()
    private val bracketCountryRegex = Regex("\\[([A-Za-z]{2})\\]|\\(([A-Za-z]{2})\\)")
    private val bareCountryCodeRegex = Regex("(?<![A-Za-z])([A-Z]{2})(?![A-Za-z])", RegexOption.IGNORE_CASE)
    private val countryPunctuationRegex = Regex("[^\\p{L}\\p{N}\\s]")
    private val countryWhitespaceRegex = Regex("\\s+")
    private val countryAliases = mapOf(
        "usa" to "US", "u s a" to "US", "united states" to "US",
        "united states of america" to "US", "сша" to "US",
        "deutschland" to "DE", "germany" to "DE", "германия" to "DE",
        "россия" to "RU", "russia" to "RU", "russian federation" to "RU", "рф" to "RU",
        "singapore" to "SG", "сингапур" to "SG",
        "united kingdom" to "GB", "uk" to "GB", "great britain" to "GB", "britain" to "GB",
        "england" to "GB", "великобритания" to "GB", "англия" to "GB",
        "holland" to "NL", "netherlands" to "NL", "нидерланды" to "NL", "голландия" to "NL",
        "france" to "FR", "франция" to "FR", "japan" to "JP", "япония" to "JP",
        "canada" to "CA", "канада" to "CA", "finland" to "FI", "финляндия" to "FI",
        "sweden" to "SE", "швеция" to "SE", "switzerland" to "CH", "швейцария" to "CH",
        "hong kong" to "HK", "гонконг" to "HK", "taiwan" to "TW", "тайвань" to "TW",
        "poland" to "PL", "польша" to "PL", "turkey" to "TR", "türkiye" to "TR", "турция" to "TR",
        "india" to "IN", "индия" to "IN", "indonesia" to "ID", "индонезия" to "ID",
        "brazil" to "BR", "бразилия" to "BR", "australia" to "AU", "австралия" to "AU",
        "ukraine" to "UA", "украина" to "UA", "czechia" to "CZ", "czech republic" to "CZ", "чехия" to "CZ",
        "latvia" to "LV", "латвия" to "LV", "estonia" to "EE", "эстония" to "EE",
        "lithuania" to "LT", "литва" to "LT", "austria" to "AT", "австрия" to "AT",
        "romania" to "RO", "румыния" to "RO", "south korea" to "KR", "южная корея" to "KR",
        "israel" to "IL", "израиль" to "IL", "italy" to "IT", "италия" to "IT",
        "spain" to "ES", "испания" to "ES", "norway" to "NO", "норвегия" to "NO",
        "belgium" to "BE", "бельгия" to "BE", "ireland" to "IE", "ирландия" to "IE",
        "new zealand" to "NZ", "новая зеландия" to "NZ"
    )
    private val countryNameEntries: List<Pair<String, String>> by lazy {
        val localeNames = isoCodes.flatMap { code ->
            listOf(
                Locale("", code).getDisplayCountry(Locale.ENGLISH) to code,
                Locale("", code).getDisplayCountry(Locale("ru")) to code
            )
        }
        (localeNames + countryAliases.map { it.key to it.value })
            .mapNotNull { (name, code) ->
                val normalized = normalizeCountryText(name)
                if (normalized.length > 2) normalized to code else null
            }
            .distinctBy { it.first }
            .sortedByDescending { it.first.length }
    }

    private fun countryName(code: String): String {
        val name = Locale("", code).getDisplayCountry(Locale("ru"))
        return name.takeIf { it.isNotBlank() } ?: code
    }

    /**
     * Happ accepts SOCKS links as socks://user:pass@host:port, with Base64-encoded
     * credentials before @, or with the complete authority encoded as Base64.
     * The last form must be decoded before extracting host/port; treating the
     * encoded token as a hostname produces an invalid proxy record.
     */
    private fun parseSocksEndpoint(rawPayload: String, allowBase64Decode: Boolean = true): Pair<String, Int>? {
        val payload = rawPayload.trim().substringBefore('#').substringBefore('?')
        if (payload.isBlank()) return null

        fun parseAuthority(value: String): Pair<String, Int>? {
            val authority = value.substringAfterLast('@').trim()
            if (authority.isBlank()) return null
            val uri = runCatching { URI("socks://$value") }.getOrNull()
            val uriHost = uri?.host?.takeIf { it.isNotBlank() }
            val uriPort = uri?.port?.takeIf { it in 1..65535 }
            if (uriHost != null && uriPort != null) return uriHost to uriPort

            val host: String
            val port: Int
            if (authority.startsWith("[")) {
                val close = authority.indexOf(']')
                if (close <= 1 || authority.getOrNull(close + 1) != ':') return null
                host = authority.substring(1, close)
                port = authority.substring(close + 2).toIntOrNull() ?: return null
            } else {
                val separator = authority.lastIndexOf(':')
                if (separator <= 0) return null
                host = authority.substring(0, separator)
                port = authority.substring(separator + 1).toIntOrNull() ?: return null
            }
            return host.takeIf { it.isNotBlank() }?.let { it to port }
        }

        parseAuthority(payload)?.let { (host, port) ->
            if (port in 1..65535 && isValidSocksHost(host)) return host to port
        }

        if (!allowBase64Decode || payload.contains('@') || payload.contains(':')) return null
        val decoded = decodeBase64Utf8(payload)?.trim() ?: return null
        if (decoded.isBlank() || decoded == payload || decoded.any { it.isISOControl() }) return null
        val authority = decoded.substringAfter("://", decoded)
        return parseSocksEndpoint(authority, allowBase64Decode = false)
    }

    /**
     * Validates SOCKS endpoint hosts without resolving ordinary DNS names.
     * IPv6 literals are parsed locally; DNS names must use valid ASCII/IDN labels.
     */
    private fun isValidSocksHost(rawHost: String): Boolean {
        val host = rawHost.removePrefix("[").removeSuffix("]").trim()
        if (host.isEmpty() || host.length > 253 || host.any { it.isWhitespace() || it.isISOControl() }) return false

        if (host.contains(':')) {
            if (!host.matches(Regex("[0-9A-Fa-f:.]+"))) return false
            return runCatching { java.net.InetAddress.getByName(host) is java.net.Inet6Address }.getOrDefault(false)
        }

        if (host.matches(Regex("[0-9.]+"))) {
            val octets = host.split('.')
            return octets.size == 4 && octets.all { part ->
                part.isNotEmpty() && part.length <= 3 && part.toIntOrNull()?.let { it in 0..255 } == true
            }
        }

        return host.split('.').all { label ->
            label.isNotEmpty() && label.length <= 63 &&
                label.firstOrNull()?.let { it.isLetterOrDigit() } == true &&
                label.lastOrNull()?.let { it.isLetterOrDigit() } == true &&
                label.all { it.isLetterOrDigit() || it == '-' }
        }
    }

    /** Parses legacy ShadowsocksR links (Base64 of server:port:protocol:method:obfs:password). */
    private fun parseShadowsocksREndpoint(payload: String): Pair<String, Int>? {
        val decoded = decodeBase64Utf8(payload.substringBefore('#').trim()) ?: return null
        val serverPart = decoded.substringBefore("/?").substringBefore('?')
        val fields = serverPart.split(':')
        if (fields.size < 6) return null
        val host = fields[0].trim().removePrefix("[").removeSuffix("]")
        val port = fields[1].toIntOrNull() ?: return null
        if (host.isBlank() || port !in 1..65535) return null
        return host to port
    }

    private fun parseShadowsocksEndpoint(payload: String): Pair<String, Int>? {
        val cleanPayload = payload.trim().substringBefore('#')
        if (cleanPayload.isBlank()) return null

        // Support both SIP002 (base64(method:password)@host:port) and the
        // legacy fully-Base64-encoded method:password@host:port form.
        val decodedPart = if (!cleanPayload.contains('@') && !cleanPayload.substringBefore('?').contains(':')) {
            decodeBase64Utf8(cleanPayload.substringBefore('?')) ?: cleanPayload
        } else cleanPayload

        // SIP002 plugin links may include a slash before ?plugin=... .
        // That slash belongs to the URI path, not to the numeric port.
        val authority = decodedPart.substringAfterLast('@')
            .substringBefore('?')
            .substringBefore('#')
            .substringBefore('/')
            .trim()
        if (authority.isBlank()) return null

        val host: String
        val port: Int
        if (authority.startsWith("[")) {
            val close = authority.indexOf(']')
            if (close <= 1 || authority.getOrNull(close + 1) != ':') return null
            host = authority.substring(1, close)
            port = authority.substring(close + 2).toIntOrNull() ?: return null
        } else {
            val separator = authority.lastIndexOf(':')
            if (separator <= 0) return null
            host = authority.substring(0, separator)
            port = authority.substring(separator + 1).toIntOrNull() ?: return null
        }

        if (host.isBlank() || host.length > 253 || host.any { it.isWhitespace() || it.isISOControl() }) return null
        if (port !in 1..65535) return null
        return host to port
    }

    private fun padBase64(value: String): String {
        val normalized = value.replace('-', '+').replace('_', '/')
        return normalized + "=".repeat((4 - normalized.length % 4) % 4)
    }

    private fun stableId(value: String): String = java.security.MessageDigest.getInstance("SHA-256")
        .digest(value.toByteArray(Charsets.UTF_8)).take(12).joinToString("") { "%02x".format(it) }
}


/** Validates a deliberately bounded IPv4 range for opt-in, authorized diagnostics. */
internal object Ipv4RangeParser {
    private const val MAX_SINGLE_PREFIX = 24
    private const val MAX_RANGES = 4
    private const val MAX_TOTAL_ADDRESSES = 1024
    private const val MAX_SINGLE_ADDRESSES = 256

    fun parse(input: String): List<String>? {
        val value = input.trim()
        if (value.isEmpty()) return null

        // Explicit inclusive range: 192.168.1.10-192.168.1.80
        if ('-' in value) {
            if (value.count { it == '-' } != 1 || '/' in value) return null
            val (startText, endText) = value.split('-', limit = 2)
            val start = ipv4ToLong(startText.trim()) ?: return null
            val end = ipv4ToLong(endText.trim()) ?: return null
            if (start > end) return null
            val count = end - start + 1
            if (count > MAX_SINGLE_ADDRESSES) return null
            if (!isAllowedTarget(start) || !isAllowedTarget(end)) return null
            return (start..end).map(::longToIpv4)
        }

        val parts = value.split('/')
        if (parts.size !in 1..2) return null
        val base = ipv4ToLong(parts[0]) ?: return null
        val prefix = if (parts.size == 2) parts[1].toIntOrNull() ?: return null else 32
        if (prefix !in MAX_SINGLE_PREFIX..32) return null
        val hostBits = 32 - prefix
        val count = 1L shl hostBits
        if (count > MAX_SINGLE_ADDRESSES) return null
        val mask = (0xFFFF_FFFFL shl hostBits) and 0xFFFF_FFFFL
        val network = base and mask
        // Exclude network and broadcast addresses for ordinary subnets.
        // /31 point-to-point and /32 host routes have no broadcast address to skip.
        val firstHost = if (prefix <= 30) network + 1 else network
        val lastHostExclusive = if (prefix <= 30) network + count - 1 else network + count
        if (!isAllowedTarget(firstHost) || !isAllowedTarget(lastHostExclusive - 1)) return null
        return (firstHost until lastHostExclusive).map(::longToIpv4)
    }

    // Reject unspecified, loopback, link-local, multicast, and reserved IPv4 space.
    // RFC1918 private ranges remain available for explicitly authorized LAN diagnostics.
    private fun isAllowedTarget(address: Long): Boolean {
        val firstOctet = (address ushr 24).toInt()
        val secondOctet = ((address ushr 16) and 255).toInt()
        return when {
            firstOctet == 0 -> false
            firstOctet == 127 -> false
            firstOctet == 169 && secondOctet == 254 -> false
            firstOctet in 224..255 -> false
            else -> true
        }
    }

    /** Parses up to four explicit CIDRs, IP ranges, or individual IPs, removes overlaps, and caps the total at 1024 hosts. */
    fun parseMany(input: String): List<String>? {
        val ranges = input.lineSequence()
            .flatMap { it.split(',', ';').asSequence() }
            .map(String::trim)
            .filter(String::isNotEmpty)
            .toList()
        if (ranges.isEmpty() || ranges.size > MAX_RANGES) return null
        val unique = LinkedHashSet<String>()
        for (range in ranges) {
            val addresses = parse(range) ?: return null
            for (address in addresses) {
                unique.add(address)
                if (unique.size > MAX_TOTAL_ADDRESSES) return null
            }
        }
        return unique.toList()
    }

    private fun ipv4ToLong(value: String): Long? {
        val octets = value.split('.')
        if (octets.size != 4) return null
        val nums = octets.map { it.toIntOrNull() ?: return null }
        if (nums.any { it !in 0..255 }) return null
        return nums.fold(0L) { acc, n -> (acc shl 8) or n.toLong() }
    }

    private fun longToIpv4(value: Long): String = listOf(24, 16, 8, 0)
        .joinToString(".") { shift -> ((value shr shift) and 255).toString() }
}

data class SourceFetchResult(val name: String, val items: List<ProxyItem>, val error: String?)
data class FetchSummary(val discoveredCount: Int, val sourceCounts: Map<String, Int>, val sourceErrors: Map<String, String> = emptyMap())
data class FetchResult(val items: List<ProxyItem>, val sourceCounts: Map<String, Int>, val sourceErrors: Map<String, String> = emptyMap())
data class OpenEndpoint(val host: String, val port: Int, val latencyMs: Int, val protocol: String = "TCP", val status: String = "Открытый TCP-порт · прокси не подтверждён") {
    /** Port-number hint only; it is not protocol detection. */
    val portHint: String get() = when (port) {
        1080 -> "Часто используется для SOCKS-прокси · не подтверждено"
        3128 -> "Часто используется для HTTP-прокси · не подтверждено"
        4145 -> "Встречается у SOCKS-прокси · не подтверждено"
        8080, 8081, 8888 -> "HTTP / веб-сервис · назначение не подтверждено"
        8118 -> "Часто используется для HTTP-прокси · не подтверждено"
        8388 -> "Часто используется Shadowsocks · не подтверждено"
        443, 2053, 2083, 2087, 2096, 8443 -> "TLS/HTTPS или прокси-транспорт · не подтверждено"
        9050, 9150 -> "Часто используется SOCKS для Tor · не подтверждено"
        else -> "Открытый TCP-порт · протокол неизвестен"
    }
}
data class EndpointScanResult(val endpoints: List<OpenEndpoint>, val message: String)

data class ProxyItem(
    val id: String,
    val host: String,
    val port: Int,
    val protocol: String,
    val source: String,
    val rawConfig: String,
    val checkStatus: String = "Не проверен",
    val latencyMs: Int? = null,
    val favorite: Boolean = false,
    val checkedAt: Long? = null,
    val title: String = "",
    val country: String = "",
    val countryCode: String = "",
    val city: String = ""
) {
    /** True only when the endpoint passed the protocol-aware probe or its TCP port answered. */
    val isTcpReachable: Boolean get() =
        checkStatus.startsWith("TCP доступен") || isTunnelVerified

    /** A real HTTP 204 round-trip through a supported proxy protocol; raw TCP checks do not qualify. */
    val isTunnelVerified: Boolean get() = checkStatus.startsWith("Проверен через generate_204") || checkStatus.startsWith("Проверен через HTTPS-туннель")

    val isChecked: Boolean get() = checkedAt != null
    val supportsNativeTunnelCheck: Boolean get() = protocol.uppercase(Locale.ROOT) in setOf("SOCKS4", "SOCKS5", "HTTP", "HTTPS", "VLESS")
    /** Retry unverified native-protocol endpoints after 10 minutes; TCP reachability is not completion. */
    val needsNativeTunnelCheck: Boolean get() = supportsNativeTunnelCheck && !isTunnelVerified &&
        (checkedAt == null || System.currentTimeMillis() - checkedAt >= 10 * 60 * 1000L)
    /** Only a successful end-to-end HTTP 204 proxy tunnel may be exported to HAPP. */
    val isExportReady: Boolean get() = isTunnelVerified && latencyMs != null && checkedAt != null && rawConfig.isNotBlank()

    /** Quality is meaningful only when the proxy actually completed the generate_204 request. */
    val qualityScore: Int get() {
        if (!isTunnelVerified || latencyMs == null) return 0
        return when {
            latencyMs < 100 -> 90
            latencyMs < 250 -> 80
            latencyMs < 500 -> 65
            latencyMs < 900 -> 45
            else -> 25
        }
    }
}


/** Builds a sing-box outbound only when the complete proxy tunnel was verified. */
internal fun singBoxOutboundForVerified(item: ProxyItem): JSONObject? {
    if (!item.isExportReady || item.latencyMs == null || item.checkedAt == null) return null
    val raw = item.rawConfig.trim()
    val outbound = JSONObject().put("tag", "proxy-${item.id}").put("server", item.host).put("server_port", item.port)
    when (item.protocol.uppercase(Locale.ROOT)) {
        "SOCKS4", "SOCKS5" -> {
            outbound.put("type", "socks").put("version", if (item.protocol.equals("SOCKS4", true)) "4" else "5")
            parseProxyCredentials(raw)?.let { (username, password) ->
                outbound.put("username", username)
                if (item.protocol.equals("SOCKS5", true)) outbound.put("password", password)
            }
        }
        "HTTP", "HTTPS" -> {
            outbound.put("type", "http")
            parseProxyCredentials(raw)?.let { (username, password) ->
                outbound.put("username", username).put("password", password)
            }
            if (item.protocol.equals("HTTPS", true)) outbound.put("tls", JSONObject().put("enabled", true).put("server_name", item.host))
        }
        "VLESS" -> {
            val config = VlessTcpTls.parse(raw) ?: return null
            if (!config.host.equals(item.host, true) || config.port != item.port) return null
            outbound.put("type", "vless").put("uuid", config.id.toString()).put("network", "tcp")
                .put("tls", JSONObject().put("enabled", true).put("server_name", config.serverName))
        }
        else -> return null
    }
    if (outbound.optString("type").isBlank()) return null
    return outbound
}

/** Standard sing-box profile for Hiddify; only verified and representable nodes are included. */
internal fun buildHiddifySingBoxConfig(items: Iterable<ProxyItem>): String {
    val outbounds = items.asSequence().filter { it.isExportReady }.distinctBy { it.rawConfig.trim() }
        .mapNotNull(::singBoxOutboundForVerified).toList()
    require(outbounds.isNotEmpty()) { "Нет проверенных туннелей, поддерживаемых форматом Hiddify/sing-box" }
    return JSONObject()
        .put("\$schema", "https://sing-box.sagernet.org/schema.json")
        .put("log", JSONObject().put("level", "warn"))
        .put("outbounds", JSONArray(outbounds))
        .put("route", JSONObject().put("final", outbounds.first().getString("tag")))
        .toString(2)
}


/**
 * Builds HAPP's Xray JSON-array import format. Each array entry is a complete,
 * standalone Xray profile for one verified server; sing-box JSON is not accepted here.
 * HAPP passes these profiles to Xray unchanged, so only supported, fully verified
 * SOCKS5 and VLESS TCP+TLS nodes are emitted.
 */
internal fun buildHappVerifiedJson(items: Iterable<ProxyItem>): String {
    val profiles = items.asSequence()
        .filter { it.isExportReady }
        .distinctBy { it.rawConfig.trim() }
        .mapNotNull { item ->
            val outbound = JSONObject()
                .put("tag", "proxy")
            when (item.protocol.uppercase(Locale.ROOT)) {
                "SOCKS5" -> {
                    val server = JSONObject()
                        .put("address", item.host)
                        .put("port", item.port)
                    parseProxyCredentials(item.rawConfig)?.let { (username, password) ->
                        server.put("users", JSONArray().put(JSONObject().put("user", username).put("pass", password)))
                    }
                    outbound.put("protocol", "socks")
                        .put("settings", JSONObject().put("servers", JSONArray().put(server)))
                }
                "VLESS" -> {
                    val config = VlessTcpTls.parse(item.rawConfig) ?: return@mapNotNull null
                    if (!config.host.equals(item.host, true) || config.port != item.port) return@mapNotNull null
                    outbound.put("protocol", "vless")
                        .put("settings", JSONObject().put("vnext", JSONArray().put(
                            JSONObject().put("address", config.host).put("port", config.port)
                                .put("users", JSONArray().put(
                                    JSONObject().put("id", config.id.toString()).put("encryption", "none")
                                ))
                        )))
                        .put("streamSettings", JSONObject()
                            .put("network", "tcp")
                            .put("security", "tls")
                            .put("tlsSettings", JSONObject()
                                .put("serverName", config.serverName)
                                .put("allowInsecure", false)
                            )
                        )
                }
                else -> return@mapNotNull null
            }
            val inbound = JSONObject()
                .put("tag", "socks-in")
                .put("listen", "127.0.0.1")
                .put("port", 10808)
                .put("protocol", "socks")
                .put("settings", JSONObject().put("auth", "noauth").put("udp", true))
            val label = proxyDisplayName(item).take(30).ifBlank { "Verified proxy" }
            JSONObject()
                .put("log", JSONObject().put("loglevel", "warning"))
                .put("inbounds", JSONArray().put(inbound))
                .put("outbounds", JSONArray().put(outbound).put(JSONObject().put("protocol", "freedom").put("tag", "direct")))
                .put("remarks", label)
                .put("meta", JSONObject().put("serverDescription", "HTTPS tunnel verified · ${item.latencyMs} ms"))
        }
        .toList()
    require(profiles.isNotEmpty()) {
        "Нет проверенных SOCKS5/VLESS TCP+TLS узлов, поддерживаемых JSON-импортом HAPP"
    }
    return JSONArray(profiles).toString(2)
}

/** Selects only working, unique configs for verified-only export. */
internal fun verifiedExportItems(items: Iterable<ProxyItem>): List<ProxyItem> =
    items.asSequence().filter { it.isExportReady }.distinctBy { it.rawConfig.trim() }.toList()

/** Merge geolocation updates into the complete in-memory list without dropping unqueried proxies. */
internal fun mergeResolvedGeoResults(original: List<ProxyItem>, resolved: List<ProxyItem>): List<ProxyItem> {
    val byHost = resolved.associateBy { it.host }
    return original.map { item ->
        val geo = byHost[item.host] ?: return@map item
        item.copy(
            country = item.country.ifBlank { geo.country },
            countryCode = item.countryCode.ifBlank { geo.countryCode },
            city = item.city.ifBlank { geo.city }
        )
    }
}


/** Decodes RFC 4648 Base64 without requiring Android API 26 java.util.Base64. */
private fun decodeBase64Utf8(value: String): String? {
    val normalized = value.trim().replace('-', '+').replace('_', '/')
    if (normalized.isEmpty() || normalized.length % 4 == 1) return null
    if (!normalized.matches(Regex("[A-Za-z0-9+/]*={0,2}"))) return null
    val unpadded = normalized.substringBefore('=')
    val output = java.io.ByteArrayOutputStream()
    var accumulator = 0
    var bitCount = 0
    for (character in unpadded) {
        val digit = when (character) {
            in 'A'..'Z' -> character.code - 'A'.code
            in 'a'..'z' -> character.code - 'a'.code + 26
            in '0'..'9' -> character.code - '0'.code + 52
            '+' -> 62
            '/' -> 63
            else -> return null
        }
        accumulator = (accumulator shl 6) or digit
        bitCount += 6
        if (bitCount >= 8) {
            bitCount -= 8
            output.write((accumulator shr bitCount) and 0xFF)
            accumulator = accumulator and ((1 shl bitCount) - 1)
        }
    }
    if (output.size() == 0 || bitCount == 6) return null
    val bytes = output.toByteArray()
    val decoded = String(bytes, Charsets.UTF_8)
    // Reject malformed UTF-8 instead of silently replacing invalid sequences.
    if (!decoded.toByteArray(Charsets.UTF_8).contentEquals(bytes)) return null
    return decoded.takeIf { it.none(Char::isISOControl) }
}

/** Reads plain, percent-encoded, partial-Base64 and full-Base64 proxy credentials. */
internal fun parseProxyCredentials(rawConfig: String): Pair<String, String>? {
    val rawUserInfo = runCatching { URI(rawConfig).rawUserInfo }.getOrNull()
    val encodedOrPlain = rawUserInfo ?: run {
        val payload = rawConfig.substringAfter("://", "").substringBefore('#').substringBefore('?')
        val decodedAuthority = decodeBase64Utf8(payload) ?: return null
        val authority = decodedAuthority.substringAfter("://", decodedAuthority)
        authority.substringBeforeLast('@', "").takeIf { it.isNotEmpty() } ?: return null
    }
    val uriDecoded = runCatching {
        java.net.URLDecoder.decode(encodedOrPlain.replace("+", "%2B"), "UTF-8")
    }.getOrDefault(encodedOrPlain)
    val credentials = if (uriDecoded.contains(':')) uriDecoded else decodeBase64Utf8(uriDecoded) ?: return null
    val separator = credentials.indexOf(':')
    if (separator <= 0) return null
    return credentials.substring(0, separator) to credentials.substring(separator + 1)
}
