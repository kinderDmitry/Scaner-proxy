package com.happ.proxyfinder

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.ParcelFileDescriptor
import android.system.OsConstants
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.Closeable
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ServerSocket
import java.net.Socket
import java.net.URL
import javax.net.ssl.HttpsURLConnection
import java.lang.reflect.InvocationHandler
import java.lang.reflect.Proxy as JavaProxy

internal data class ProxyExitGeo(
    val country: String,
    val countryCode: String,
    val city: String
)

internal fun parseProxyExitGeo(provider: String, json: JSONObject): ProxyExitGeo? {
    val country: String
    val code: String
    val city: String
    when (provider) {
        "ipwho.is" -> {
            if (!json.optBoolean("success")) return null
            country = json.optString("country").trim()
            code = json.optString("country_code").trim().uppercase(java.util.Locale.ROOT)
            city = json.optString("city").trim().takeUnless { it == "null" }.orEmpty()
        }
        "ipapi.co" -> {
            if (json.optBoolean("error")) return null
            country = json.optString("country_name").trim()
            code = json.optString("country_code").trim().uppercase(java.util.Locale.ROOT)
            city = json.optString("city").trim().takeUnless { it == "null" }.orEmpty()
        }
        else -> return null
    }
    if (country.isBlank() || code.length != 2 || !code.all { it in 'A'..'Z' }) return null
    return ProxyExitGeo(country, code, city)
}

internal data class SingBoxProbeResult(
    val latencyMs: Int,
    val downloadMbps: Double?,
    val serviceStatuses: Map<String, Int?>,
    val exitGeo: ProxyExitGeo? = null
)

internal class SingBoxProbeEngine(context: Context) : Closeable {
    private val appContext = context.applicationContext
    private val connectivity = appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
    private val lock = Any()
    private var serviceLifecycle: SingBoxServiceLifecycle? = null
    private var platformProxy: Any? = null
    private var handlerProxy: Any? = null

    suspend fun check(item: ProxyItem): SingBoxProbeResult = withContext(Dispatchers.IO) {
        synchronized(lock) { checkBlocking(item) }
    }

    private fun checkBlocking(item: ProxyItem): SingBoxProbeResult {
        val outbound = singBoxOutboundForProbe(item)
            ?: throw UnsupportedOperationException("Конфигурация ${item.protocol} или её транспорт не поддерживаются sing-box")
        val localPort = ServerSocket(0).use { it.localPort }
        val outboundTag = outbound.getString("tag")
        val config = JSONObject()
            .put("log", JSONObject().put("level", "error"))
            .put("dns", JSONObject()
                .put("servers", JSONArray().put(JSONObject().put("type", "local").put("tag", "local")))
                .put("final", "local"))
            .put("inbounds", JSONArray().put(
                JSONObject().put("type", "mixed").put("tag", "probe-in")
                    .put("listen", "127.0.0.1").put("listen_port", localPort)
            ))
            .put("outbounds", JSONArray().put(outbound)
                .put(JSONObject().put("type", "direct").put("tag", "direct")))
            .put("route", JSONObject().put("final", outboundTag).put("auto_detect_interface", true))

        val server = ensureCommandServer()
        val overrideClass = Class.forName("io.nekohasekai.libbox.OverrideOptions")
        val options = overrideClass.getConstructor().newInstance()
        invokeSetter(options, "setAutoRedirect", false)
        server.startOrReload(config.toString(), options)
        awaitLocalListener(localPort)

        return run {

            val proxy = Proxy(Proxy.Type.HTTP, InetSocketAddress("127.0.0.1", localPort))
            val started = System.nanoTime()
            val controlStatus = requestStatus(proxy, "https://cp.cloudflare.com/generate_204")
            if (controlStatus != 204) throw IllegalStateException("Контрольный HTTPS-запрос вернул HTTP $controlStatus")
            val latency = ((System.nanoTime() - started) / 1_000_000L).toInt().coerceAtLeast(1)

            val services = linkedMapOf<String, Int?>()
            services["YouTube"] = runCatching { requestStatus(proxy, "https://www.youtube.com/generate_204") }.getOrNull()
            services["Instagram"] = runCatching { requestStatus(proxy, "https://www.instagram.com/robots.txt") }.getOrNull()
            services["Telegram"] = runCatching { requestStatus(proxy, "https://api.telegram.org/getMe") }.getOrNull()

            val speed = runCatching { measureDownloadMbps(proxy) }.getOrNull()
            // GeoIP is queried through the candidate tunnel, so the location reflects
            // the actual egress IP rather than the proxy server's DNS address.
            val exitGeo = runCatching { lookupExitGeo(proxy) }.getOrNull()
            SingBoxProbeResult(latency, speed, services, exitGeo)
        }
    }

    private fun ensureCommandServer(): SingBoxServiceLifecycle {
        serviceLifecycle?.let { return it }
        val base = appContext.filesDir.resolve("singbox-probe").apply { mkdirs() }
        val working = base.resolve("work").apply { mkdirs() }
        val temp = base.resolve("temp").apply { mkdirs() }

        val setupClass = Class.forName("io.nekohasekai.libbox.SetupOptions")
        val setup = setupClass.getConstructor().newInstance()
        invokeSetter(setup, "setBasePath", base.absolutePath)
        invokeSetter(setup, "setWorkingPath", working.absolutePath)
        invokeSetter(setup, "setTempPath", temp.absolutePath)
        invokeSetter(setup, "setFixAndroidStack", true)
        invokeSetter(setup, "setCommandServerListenPort", 0)
        invokeSetter(setup, "setLogMaxLines", 80)
        invokeSetter(setup, "setDebug", false)
        val libboxClass = Class.forName("io.nekohasekai.libbox.Libbox")
        libboxClass.getMethod("setup", setupClass).invoke(null, setup)

        val platformClass = Class.forName("io.nekohasekai.libbox.PlatformInterface")
        val handlerClass = Class.forName("io.nekohasekai.libbox.CommandServerHandler")
        platformProxy = createPlatformProxy(platformClass)
        handlerProxy = createHandlerProxy(handlerClass)
        val serverClass = Class.forName("io.nekohasekai.libbox.CommandServer")
        val nativeServer = serverClass.getConstructor(handlerClass, platformClass)
            .newInstance(handlerProxy, platformProxy)
        serverClass.getMethod("start").invoke(nativeServer)
        return SingBoxServiceLifecycle(
            startOrReload = { content, serviceOptions ->
                serverClass.getMethod("startOrReloadService", String::class.java, overrideOptionsClass())
                    .invoke(nativeServer, content, serviceOptions)
            },
            closeService = {
                serverClass.getMethod("closeService").invoke(nativeServer)
            },
            closeServer = {
                serverClass.getMethod("close").invoke(nativeServer)
            }
        ).also { serviceLifecycle = it }
    }

    private fun overrideOptionsClass(): Class<*> =
        Class.forName("io.nekohasekai.libbox.OverrideOptions")

    private fun createHandlerProxy(type: Class<*>): Any =
        JavaProxy.newProxyInstance(type.classLoader, arrayOf(type), InvocationHandler { _, method, _ ->
            when (method.name) {
                "connectSSHAgent" -> -1
                "getSystemProxyStatus" -> Class.forName("io.nekohasekai.libbox.SystemProxyStatus").getConstructor().newInstance()
                "toString" -> "ScanerProxyCommandServerHandler"
                "hashCode" -> System.identityHashCode(this)
                "equals" -> false
                else -> null
            }
        })

    private fun createPlatformProxy(type: Class<*>): Any =
        JavaProxy.newProxyInstance(type.classLoader, arrayOf(type), InvocationHandler { _, method, args ->
            when (method.name) {
                "usePlatformAutoDetectInterfaceControl" -> true
                "autoDetectInterfaceControl" -> {
                    val fd = (args?.getOrNull(0) as? Number)?.toInt()
                        ?: throw IllegalArgumentException("sing-box передал пустой socket fd")
                    bindSocketToPhysicalNetwork(fd)
                    null
                }
                "openTun" -> throw UnsupportedOperationException("TUN не используется в режиме проверки прокси")
                "useProcFS" -> false
                "findConnectionOwner" -> throw UnsupportedOperationException("Определение владельца соединения не требуется для mixed inbound")
                "startDefaultInterfaceMonitor" -> {
                    val listener = args?.getOrNull(0) ?: return@InvocationHandler null
                    notifyDefaultInterface(listener)
                    null
                }
                "closeDefaultInterfaceMonitor" -> null
                "getInterfaces" -> createNetworkInterfaceIterator()
                "underNetworkExtension" -> false
                "includeAllNetworks" -> false
                "readWIFIState" -> null
                "systemCertificates" -> createStringIterator(emptyList())
                "clearDNSCache" -> null
                "sendNotification" -> null
                "toString" -> "ScanerProxyPlatformInterface"
                "hashCode" -> System.identityHashCode(this)
                "equals" -> false
                else -> defaultValue(method.returnType)
            }
        })

    private fun selectPhysicalNetwork(): Network {
        val candidates = connectivity.allNetworks.mapNotNull { network ->
            val caps = connectivity.getNetworkCapabilities(network) ?: return@mapNotNull null
            val wifi = caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
            val cellular = caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)
            val ethernet = caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
            val vpn = caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
            val internet = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            if (isEligibleProxyProbeNetwork(internet, vpn, wifi, cellular, ethernet)) network else null
        }
        return candidates.firstOrNull { network ->
            connectivity.getNetworkCapabilities(network)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
        } ?: candidates.firstOrNull() ?: throw IllegalStateException("Нет физической сети с доступом в интернет")
    }

    private fun bindSocketToPhysicalNetwork(fd: Int) {
        val network = selectPhysicalNetwork()
        val descriptor = ParcelFileDescriptor.fromFd(fd)
        try {
            network.bindSocket(descriptor.fileDescriptor)
        } finally {
            descriptor.close()
        }
    }

    private fun notifyDefaultInterface(listener: Any) {
        val network = selectPhysicalNetwork()
        val properties = connectivity.getLinkProperties(network) ?: return
        val name = properties.interfaceName ?: return
        val iface = java.net.NetworkInterface.getByName(name) ?: return
        val expensive = connectivity.getNetworkCapabilities(network)
            ?.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED) != true
        listener.javaClass.getMethod(
            "updateDefaultInterface", String::class.java, Int::class.javaPrimitiveType,
            Boolean::class.javaPrimitiveType, Boolean::class.javaPrimitiveType
        ).invoke(listener, name, iface.index, expensive, false)
    }

    private fun createNetworkInterfaceIterator(): Any {
        val physical = connectivity.allNetworks.mapNotNull { network ->
            val caps = connectivity.getNetworkCapabilities(network) ?: return@mapNotNull null
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) ||
                !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) return@mapNotNull null
            val properties = connectivity.getLinkProperties(network) ?: return@mapNotNull null
            val name = properties.interfaceName ?: return@mapNotNull null
            val iface = runCatching { java.net.NetworkInterface.getByName(name) }.getOrNull()
                ?: return@mapNotNull null
            if (!runCatching { iface.isUp && !iface.isLoopback }.getOrDefault(false)) return@mapNotNull null
            Triple(iface, properties, caps)
        }.distinctBy { it.first.name }

        val boxClass = Class.forName("io.nekohasekai.libbox.NetworkInterface")
        val values = physical.map { (iface, properties, caps) ->
            boxClass.getConstructor().newInstance().also { value ->
                invokeSetter(value, "setName", iface.name)
                invokeSetter(value, "setIndex", iface.index)
                invokeSetter(value, "setMtu", runCatching { iface.mtu }.getOrDefault(1500))
                invokeSetter(value, "setFlags", OsConstants.IFF_UP or OsConstants.IFF_RUNNING)
                invokeSetter(value, "setMetered", !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED))
                invokeSetter(value, "setAddresses", createStringIterator(iface.interfaceAddresses.mapNotNull { address ->
                    address.address?.hostAddress?.let { "$it/${address.networkPrefixLength}" }
                }))
                invokeSetter(value, "setDnsServer", createStringIterator(properties.dnsServers.mapNotNull { it.hostAddress }))
                invokeSetter(value, "setDnsSearchDomain", createStringIterator(
                    properties.domains?.split(Regex("[,\\s]+"))?.filter { it.isNotBlank() }.orEmpty()
                ))
                invokeSetter(value, "setGateway", createStringIterator(
                    properties.routes.filter { it.destination.prefixLength == 0 }
                        .mapNotNull { it.gateway }.filterNot { it.isAnyLocalAddress }
                        .mapNotNull { it.hostAddress }
                ))
                val kind = when {
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "InterfaceTypeWIFI"
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "InterfaceTypeCellular"
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "InterfaceTypeEthernet"
                    else -> "InterfaceTypeOther"
                }
                val typeValue = runCatching {
                    Class.forName("io.nekohasekai.libbox.Libbox").getField(kind).getInt(null)
                }.getOrDefault(0)
                invokeSetter(value, "setType", typeValue)
            }
        }
        val iteratorClass = Class.forName("io.nekohasekai.libbox.NetworkInterfaceIterator")
        return createIterator(iteratorClass, values)
    }

    private fun createStringIterator(values: List<String>): Any {
        val type = Class.forName("io.nekohasekai.libbox.StringIterator")
        return createIterator(type, values)
    }

    private fun createIterator(type: Class<*>, values: List<Any>): Any {
        var index = 0
        return JavaProxy.newProxyInstance(type.classLoader, arrayOf(type), InvocationHandler { _, method, _ ->
            when (method.name) {
                "hasNext" -> index < values.size
                "next" -> values.getOrNull(index++) ?: throw NoSuchElementException("Iterator exhausted")
                "len" -> values.size
                "toString" -> "ScanerProxyIterator"
                "hashCode" -> System.identityHashCode(values)
                "equals" -> false
                else -> defaultValue(method.returnType)
            }
        })
    }

    private fun awaitLocalListener(port: Int) {
        repeat(50) {
            try {
                Socket().use { it.connect(InetSocketAddress("127.0.0.1", port), 150) }
                return
            } catch (_: Exception) {
                Thread.sleep(100)
            }
        }
        throw IllegalStateException("sing-box не открыл локальный тестовый порт")
    }

    private fun requestStatus(proxy: Proxy, address: String): Int {
        val connection = URL(address).openConnection(proxy) as HttpsURLConnection
        try {
            connection.connectTimeout = 6500
            connection.readTimeout = 8000
            connection.requestMethod = "GET"
            connection.instanceFollowRedirects = true
            connection.useCaches = false
            connection.setRequestProperty("Cache-Control", "no-cache")
            connection.setRequestProperty("Pragma", "no-cache")
            connection.setRequestProperty("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
            connection.setRequestProperty("Accept-Language", "en-US,en;q=0.9")
            connection.setRequestProperty(
                "User-Agent",
                "Mozilla/5.0 (Linux; Android 14; Mobile) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"
            )
            val status = connection.responseCode
            // Consume only a small response prefix: these probes test reachability, not page content.
            runCatching {
                (if (status in 200..399) connection.inputStream else connection.errorStream)?.use { stream ->
                    val buffer = ByteArray(4096)
                    var remaining = 16 * 1024
                    while (remaining > 0) {
                        val count = stream.read(buffer, 0, minOf(buffer.size, remaining))
                        if (count <= 0) break
                        remaining -= count
                    }
                }
            }
            return status
        } finally {
            connection.disconnect()
        }
    }

    private fun lookupExitGeo(proxy: Proxy): ProxyExitGeo? {
        val providers = listOf(
            "ipwho.is" to "https://ipwho.is/?fields=success,country,country_code,city",
            "ipapi.co" to "https://ipapi.co/json/"
        )
        for ((provider, address) in providers) {
            val connection = runCatching {
                URL(address).openConnection(proxy) as HttpsURLConnection
            }.getOrNull() ?: continue
            try {
                connection.connectTimeout = 4500
                connection.readTimeout = 5500
                connection.instanceFollowRedirects = true
                connection.useCaches = false
                connection.setRequestProperty("User-Agent", "Scaner-Proxy-X/1.11")
                if (connection.responseCode !in 200..299) continue
                val body = connection.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText().take(16_384) }
                parseProxyExitGeo(provider, JSONObject(body))?.let { return it }
            } catch (_: Exception) {
                // Try the independent provider below.
            } finally {
                connection.disconnect()
            }
        }
        return null
    }

    private fun measureDownloadMbps(proxy: Proxy): Double? {
        val connection = URL("https://speed.cloudflare.com/__down?bytes=1000000")
            .openConnection(proxy) as HttpsURLConnection
        try {
            connection.connectTimeout = 6500
            connection.readTimeout = 12000
            connection.setRequestProperty("Cache-Control", "no-cache")
            val started = System.nanoTime()
            if (connection.responseCode !in 200..299) return null
            var received = 0L
            connection.inputStream.use { input ->
                val buffer = ByteArray(32 * 1024)
                while (received < 1_000_000L) {
                    val read = input.read(buffer, 0, minOf(buffer.size.toLong(), 1_000_000L - received).toInt())
                    if (read < 0) break
                    received += read
                }
            }
            val elapsedSeconds = (System.nanoTime() - started) / 1_000_000_000.0
            if (received < 64 * 1024 || elapsedSeconds <= 0.0) return null
            return received * 8.0 / elapsedSeconds / 1_000_000.0
        } finally {
            connection.disconnect()
        }
    }

    private fun invokeSetter(target: Any, name: String, value: Any) {
        val method = target.javaClass.methods.firstOrNull { candidate ->
            candidate.name == name && candidate.parameterCount == 1 &&
                boxed(candidate.parameterTypes[0]).isAssignableFrom(boxed(value.javaClass))
        } ?: return
        method.invoke(target, value)
    }

    private fun boxed(type: Class<*>): Class<*> = when (type) {
        Integer.TYPE -> Integer::class.java
        java.lang.Boolean.TYPE -> java.lang.Boolean::class.java
        java.lang.Long.TYPE -> java.lang.Long::class.java
        else -> type
    }

    private fun defaultValue(type: Class<*>): Any? = when (type) {
        java.lang.Boolean.TYPE -> false
        Integer.TYPE -> 0
        java.lang.Long.TYPE -> 0L
        java.lang.Float.TYPE -> 0f
        java.lang.Double.TYPE -> 0.0
        else -> null
    }

    override fun close() {
        synchronized(lock) {
            serviceLifecycle?.let { lifecycle ->
                runCatching { lifecycle.close() }
            }
            serviceLifecycle = null
            platformProxy = null
            handlerProxy = null
        }
    }
}
