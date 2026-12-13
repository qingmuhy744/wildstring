package com.wildstring.app.cast

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiManager
import android.os.Looper
import java.io.IOException
import java.io.StringReader
import java.net.DatagramPacket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.MulticastSocket
import java.net.NetworkInterface
import java.net.SocketTimeoutException
import java.net.URI
import java.util.Locale
import java.util.WeakHashMap
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import javax.xml.XMLConstants
import javax.xml.parsers.DocumentBuilderFactory
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.w3c.dom.Element
import org.w3c.dom.Node
import org.xml.sax.InputSource

object DirectDlnaDiscovery {

    fun buildMsearchPacket(st: String, mxSecs: Int = 2): String {
        val mx = mxSecs.coerceIn(1, 5)
        return buildString {
            append("M-SEARCH * HTTP/1.1\r\n")
            append("HOST: $SSDP_MULTICAST_ADDR:$SSDP_PORT\r\n")
            append("MAN: \"ssdp:discover\"\r\n")
            append("MX: $mx\r\n")
            append("ST: $st\r\n")
            append("USER-AGENT: WildString-Android/1.0 UPnP/1.1\r\n")
            append("\r\n")
        }
    }

    fun parseSsdpResponse(raw: String, sourceIp: String): SsdpAnnouncement? {
        val lines = raw.split(Regex("\\r?\\n"))
        val firstLine = lines.firstOrNull()?.trim().orEmpty()
        val validStart =
            (firstLine.startsWith("HTTP/1.", ignoreCase = true) && firstLine.contains("200")) ||
                firstLine.startsWith("NOTIFY *", ignoreCase = true)
        if (!validStart) return null

        val headers = HashMap<String, String>()
        for (line in lines.drop(1)) {
            val trimmed = line.trim()
            if (trimmed.isEmpty()) continue
            val sep = trimmed.indexOf(':')
            if (sep <= 0) continue
            val name = trimmed.substring(0, sep).trim().lowercase(Locale.US)
            val value = trimmed.substring(sep + 1).trim()
            headers[name] = value
        }

        val rawLocation = headers["location"]?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val uri = runCatching { URI(rawLocation) }.getOrNull() ?: return null
        val scheme = uri.scheme?.lowercase(Locale.US)
        if (scheme != "http" && scheme != "https") return null
        if (uri.host.isNullOrBlank()) return null

        return SsdpAnnouncement(
            location = uri.toString(),
            usn = headers["usn"].orEmpty(),
            st = headers["st"] ?: headers["nt"].orEmpty(),
            server = headers["server"].orEmpty(),
            cacheControl = headers["cache-control"],
            sourceIp = sourceIp,
        )
    }

    internal fun newSecureDocumentBuilderFactory(): DocumentBuilderFactory =
        DocumentBuilderFactory.newInstance().apply {
            isNamespaceAware = true
            isExpandEntityReferences = false
            runCatching { setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true) }
            runCatching { setFeature("http://apache.org/xml/features/disallow-doctype-decl", true) }
            runCatching { setFeature("http://xml.org/sax/features/external-general-entities", false) }
            runCatching { setFeature("http://xml.org/sax/features/external-parameter-entities", false) }
            runCatching { isXIncludeAware = false }
        }

    fun parseDeviceDescription(location: String, xml: String): DlnaDevice {
        val doc = newSecureDocumentBuilderFactory()
            .newDocumentBuilder()
            .parse(InputSource(StringReader(xml)))
        val root = doc.documentElement
            ?: throw IOException("Empty UPnP XML document from $location")

        val locUri = URI(location)
        val urlBase = directChildText(root, "URLBase")
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?.let { raw -> runCatching { URI(raw) }.getOrNull()?.takeIf { !it.host.isNullOrBlank() } }
            ?: locUri

        val rootDevice = directChild(root, "device")
            ?: throw IOException("Missing <device> element in $location")

        val candidates = ArrayList<Element>()
        collectDevices(rootDevice, candidates)

        val chosen = candidates.firstOrNull { findServiceControlUrl(it, ST_AV_TRANSPORT) != null }
            ?: throw IOException("No UPnP <device> with $ST_AV_TRANSPORT found in $location")

        val avRel = findServiceControlUrl(chosen, ST_AV_TRANSPORT)
            ?: throw IOException("Missing AVTransport controlURL")
        val avControl = resolveUpnpUrl(urlBase, avRel)
        val rcControl = findServiceControlUrl(chosen, ST_RENDERING_CONTROL)
            ?.let { rel -> runCatching { resolveUpnpUrl(urlBase, rel) }.getOrNull() }
        val cmControl = findServiceControlUrl(chosen, ST_CONNECTION_MANAGER)
            ?.let { rel -> runCatching { resolveUpnpUrl(urlBase, rel) }.getOrNull() }

        val host = locUri.host?.takeIf { it.isNotBlank() }
            ?: throw IOException("Location URL has no host: $location")
        val port = if (locUri.port > 0) locUri.port else if (locUri.scheme.equals("https", true)) 443 else 80

        val friendlyName = directChildText(chosen, "friendlyName")?.takeIf { it.isNotBlank() } ?: host
        val udn = directChildText(chosen, "UDN")?.takeIf { it.isNotBlank() } ?: location
        val manufacturer = directChildText(chosen, "manufacturer").orEmpty()
        val modelName = directChildText(chosen, "modelName").orEmpty()
        val modelDescription = directChildText(chosen, "modelDescription").orEmpty()

        return DlnaDevice(
            udn = udn,
            normalizedId = normalizedDlnaDeviceId(udn),
            friendlyName = friendlyName,
            manufacturer = manufacturer,
            modelName = modelName,
            modelDescription = modelDescription,
            location = location,
            host = host,
            port = port,
            avTransportControlUrl = avControl,
            renderingControlUrl = rcControl,
            connectionManagerUrl = cmControl,
            supportedCodecs = emptyList(),
        )
    }

    internal val searchTargets = listOf(ST_MEDIA_RENDERER, ST_AV_TRANSPORT, "upnp:rootdevice", "ssdp:all")

    internal fun isLanTransport(notVpn: Boolean, hasTransport: (Int) -> Boolean): Boolean =
        notVpn && !hasTransport(NetworkCapabilities.TRANSPORT_VPN) &&
            (hasTransport(NetworkCapabilities.TRANSPORT_WIFI) || hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET))

    private val trackedNetworks = ConcurrentHashMap<Network, Boolean>()
    private val callbackManagers = WeakHashMap<ConnectivityManager, Boolean>()
    private val callbackLock = Any()

    private fun lanAddressFor(cm: ConnectivityManager, network: Network): Pair<Network, Inet4Address>? {
        val caps = cm.getNetworkCapabilities(network) ?: return null
        if (!isLanTransport(caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN), caps::hasTransport)) return null
        val link = cm.getLinkProperties(network) ?: return null
        val addresses = link.linkAddresses.mapNotNull { it.address as? Inet4Address }
            .filterNot { it.isAnyLocalAddress || it.isLoopbackAddress || it.isLinkLocalAddress }
        val address = addresses.firstOrNull { it.isSiteLocalAddress } ?: addresses.firstOrNull() ?: return null
        return network to address
    }

    private fun nonVpnNetworkRequest(): NetworkRequest =
        NetworkRequest.Builder()
            .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
            .build()

    private fun ensureLanCallback(cm: ConnectivityManager) {
        synchronized(callbackLock) {
            if (callbackManagers.containsKey(cm)) return
            val callback = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    trackedNetworks[network] = true
                }

                override fun onLost(network: Network) {
                    trackedNetworks.remove(network)
                }
            }
            if (runCatching { cm.registerNetworkCallback(nonVpnNetworkRequest(), callback) }.isSuccess) {
                callbackManagers[cm] = true
            }
        }
    }

    // The active network may be a VPN that also advertises its underlying Wi-Fi transport.
    private fun lanNetwork(context: Context): Pair<Network, Inet4Address>? {
        val cm = context.getSystemService(ConnectivityManager::class.java) ?: return null
        cm.activeNetwork?.let { lanAddressFor(cm, it) }?.let { return it }
        ensureLanCallback(cm)
        for (network in trackedNetworks.keys) {
            lanAddressFor(cm, network)?.let { return it }
        }
        if (Looper.myLooper() == Looper.getMainLooper()) return null
        val latch = CountDownLatch(1)
        val found = AtomicReference<Pair<Network, Inet4Address>?>(null)
        val oneShot = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                trackedNetworks[network] = true
                lanAddressFor(cm, network)?.let { pair ->
                    if (found.compareAndSet(null, pair)) latch.countDown()
                }
            }

            override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) {
                trackedNetworks[network] = true
                lanAddressFor(cm, network)?.let { pair ->
                    if (found.compareAndSet(null, pair)) latch.countDown()
                }
            }
        }
        val registered = runCatching { cm.registerNetworkCallback(nonVpnNetworkRequest(), oneShot) }.isSuccess
        if (!registered) return null
        try {
            latch.await(150L, TimeUnit.MILLISECONDS)
        } finally {
            runCatching { cm.unregisterNetworkCallback(oneShot) }
        }
        return found.get() ?: trackedNetworks.keys.firstNotNullOfOrNull { lanAddressFor(cm, it) }
    }

    fun findLanIpv4(context: Context): String? = lanNetwork(context)?.second?.hostAddress

    suspend fun discover(
        context: Context,
        soapClient: UpnpSoapClient,
        httpClient: OkHttpClient,
        timeoutMs: Long = 2_400L,
    ): List<DlnaDevice> = withContext(Dispatchers.IO) {
        val announcements = scanSsdp(context, timeoutMs)
        if (announcements.isEmpty()) return@withContext emptyList()

        val loaded = coroutineScope {
            announcements.map { ann ->
                async(Dispatchers.IO) {
                    runCatching {
                        val device = fetchDeviceDescription(httpClient, ann.location)
                        val codecs = device.connectionManagerUrl?.let { cmUrl ->
                            runCatching { parseProtocolInfoCodecs(soapClient.getProtocolInfo(cmUrl)) }.getOrNull()
                        }.orEmpty()
                        device.copy(supportedCodecs = codecs)
                    }.getOrNull()
                }
            }.awaitAll().filterNotNull()
        }

        val deduped = LinkedHashMap<String, DlnaDevice>()
        for (dev in loaded) {
            if (!deduped.containsKey(dev.normalizedId)) {
                deduped[dev.normalizedId] = dev
            }
        }
        deduped.values.sortedWith(compareBy<DlnaDevice> { it.friendlyName }.thenBy { it.normalizedId })
    }

    internal suspend fun scanSsdp(context: Context, timeoutMs: Long): List<SsdpAnnouncement> {
        val appCtx = context.applicationContext
        val wifi = appCtx.getSystemService(Context.WIFI_SERVICE) as? WifiManager
        val lock = runCatching {
            wifi?.createMulticastLock("WildStringCastDiscovery")?.apply {
                setReferenceCounted(false)
                acquire()
            }
        }.getOrNull()

        var socket: MulticastSocket? = null
        try {
            val (network, address) = lanNetwork(appCtx) ?: return emptyList()
            val mcastGroup = InetAddress.getByName(SSDP_MULTICAST_ADDR)
            val sock = MulticastSocket(0).apply {
                reuseAddress = true
                timeToLive = 2
                soTimeout = 200
            }
            socket = sock
            network.bindSocket(sock)
            sock.networkInterface = NetworkInterface.getByInetAddress(address) ?: return emptyList()

            val mx = ((timeoutMs / 1000L).coerceIn(1L, 5L)).toInt()
            val probes = searchTargets.map { buildMsearchPacket(it, mx).toByteArray(Charsets.UTF_8) }

            fun sendBurst() {
                for (payload in probes) {
                    runCatching { sock.send(DatagramPacket(payload, payload.size, mcastGroup, SSDP_PORT)) }
                }
            }

            sendBurst()
            val byLocation = LinkedHashMap<String, SsdpAnnouncement>()
            val effectiveTimeout = timeoutMs.coerceAtLeast(300L)
            val start = System.currentTimeMillis()
            val deadline = start + effectiveTimeout
            var secondBurstSent = effectiveTimeout < 500L
            val buffer = ByteArray(8192)

            while (System.currentTimeMillis() < deadline) {
                if (!secondBurstSent && System.currentTimeMillis() - start >= 250L) {
                    secondBurstSent = true
                    sendBurst()
                }
                val packet = DatagramPacket(buffer, buffer.size)
                try {
                    sock.receive(packet)
                    val text = String(packet.data, packet.offset, packet.length, Charsets.UTF_8)
                    val sourceIp = packet.address?.hostAddress.orEmpty()
                    val parsed = parseSsdpResponse(text, sourceIp)
                    if (parsed != null && !byLocation.containsKey(parsed.location)) {
                        byLocation[parsed.location] = parsed
                    }
                } catch (_: SocketTimeoutException) {
                    // Poll until discovery deadline elapses.
                }
            }

            return byLocation.values.sortedBy { it.location }
        } finally {
            runCatching { socket?.close() }
            runCatching { if (lock?.isHeld == true) lock.release() }
        }
    }

    fun fetchDeviceDescription(httpClient: OkHttpClient, location: String): DlnaDevice {
        val request = Request.Builder().url(location).get().build()
        httpClient.newCall(request).execute().use { resp ->
            if (!resp.isSuccessful) {
                throw IOException("HTTP ${resp.code} fetching UPnP XML from $location")
            }
            val xml = resp.body.string()
            return parseDeviceDescription(location, xml)
        }
    }

    private fun elementName(el: Element): String = (el.localName ?: el.tagName).substringAfter(':')

    private fun directChild(parent: Element, tag: String): Element? {
        val children = parent.childNodes
        for (i in 0 until children.length) {
            val node = children.item(i)
            if (node.nodeType == Node.ELEMENT_NODE && node is Element && elementName(node) == tag) {
                return node
            }
        }
        return null
    }

    private fun directChildText(parent: Element, tag: String): String? =
        directChild(parent, tag)?.textContent?.trim()

    private fun collectDevices(device: Element, out: MutableList<Element>) {
        out.add(device)
        val list = directChild(device, "deviceList") ?: return
        val children = list.childNodes
        for (i in 0 until children.length) {
            val node = children.item(i)
            if (node.nodeType == Node.ELEMENT_NODE && node is Element && elementName(node) == "device") {
                collectDevices(node, out)
            }
        }
    }

    private fun findServiceControlUrl(device: Element, serviceType: String): String? {
        val list = directChild(device, "serviceList") ?: return null
        val children = list.childNodes
        for (i in 0 until children.length) {
            val node = children.item(i)
            if (node.nodeType != Node.ELEMENT_NODE || node !is Element || elementName(node) != "service") {
                continue
            }
            if (directChildText(node, "serviceType")?.startsWith(serviceType.substringBeforeLast(':') + ":") == true) {
                val ctrl = directChildText(node, "controlURL")?.takeIf { it.isNotEmpty() }
                if (ctrl != null) return ctrl
            }
        }
        return null
    }

    private fun resolveUpnpUrl(base: URI, rawControlUrl: String): String {
        val trimmed = rawControlUrl.trim()
        val parsed = runCatching { URI(trimmed) }.getOrNull()
        if (parsed != null && parsed.isAbsolute) return parsed.toString()
        val normalizedBase = if (base.rawPath.isNullOrEmpty()) {
            URI("${base.scheme}://${base.rawAuthority}/")
        } else {
            base
        }
        return normalizedBase.resolve(trimmed).toString()
    }
}
