package app.orcamobile.net

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.os.Handler
import android.os.Looper
import androidx.compose.runtime.mutableStateListOf
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URL
import java.util.ArrayDeque
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

data class FoundPrinter(val name: String, val type: HostType, val url: String)

/**
 * Finds printers on the local network in two ways. Those that announce themselves (mDNS / DNS-SD) are heard:
 * Moonraker with [zeroconf], OctoPrint's discovery plugin (PrusaLink announces the same service) and Duet boards.
 * Most Klipper printers stay silent, though, so every address of a home-sized network is also asked whether it is
 * a Moonraker server.
 */
class PrinterDiscovery(ctx: Context) {
    val found = mutableStateListOf<FoundPrinter>()
    private val conn = ctx.applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
    private var sweep: ExecutorService? = null

    private val nsd = ctx.applicationContext.getSystemService(Context.NSD_SERVICE) as NsdManager
    private val wifi = ctx.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
    private val main = Handler(Looper.getMainLooper())
    private val services = linkedMapOf(
        "_moonraker._tcp" to HostType.Moonraker,
        "_octoprint._tcp" to HostType.OctoPrint,
        "_duet._tcp" to HostType.Duet,
    )
    private val listeners = ArrayList<NsdManager.DiscoveryListener>()
    private var lock: WifiManager.MulticastLock? = null

    // NsdManager resolves one service at a time on Android < 14, so resolutions are queued.
    private val queue = ArrayDeque<Pair<NsdServiceInfo, HostType>>()
    private var resolving = false

    fun start() {
        if (listeners.isNotEmpty()) return
        lock = runCatching { wifi?.createMulticastLock("orca-discovery")?.apply { setReferenceCounted(false); acquire() } }.getOrNull()
        for ((service, type) in services) {
            val l = object : NsdManager.DiscoveryListener {
                override fun onDiscoveryStarted(serviceType: String) {}
                override fun onDiscoveryStopped(serviceType: String) {}
                override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {}
                override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {}
                override fun onServiceFound(info: NsdServiceInfo) { main.post { queue.add(info to type); pump() } }
                override fun onServiceLost(info: NsdServiceInfo) { main.post { found.removeAll { it.name == info.serviceName && it.type == type } } }
            }
            runCatching { nsd.discoverServices(service, NsdManager.PROTOCOL_DNS_SD, l); listeners.add(l) }
        }
        startSweep()
    }

    fun stop() {
        listeners.forEach { runCatching { nsd.stopServiceDiscovery(it) } }
        listeners.clear(); queue.clear(); resolving = false
        runCatching { lock?.release() }; lock = null
        sweep?.shutdownNow(); sweep = null
    }

    /** Asks each address of the Wi-Fi / Ethernet network (private ranges only, 254 addresses at most) for Moonraker. */
    private fun startSweep() {
        val cm = conn ?: return
        val net = cm.activeNetwork ?: return
        val caps = cm.getNetworkCapabilities(net) ?: return
        if (!caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) && !caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) return
        val own = cm.getLinkProperties(net)?.linkAddresses?.map { it.address }?.firstOrNull { it is Inet4Address && it.isSiteLocalAddress } ?: return
        val b = own.address
        val pool = Executors.newFixedThreadPool(24)
        sweep = pool
        for (last in 1..254) {
            if (last == (b[3].toInt() and 0xff)) continue
            val ip = InetAddress.getByAddress(byteArrayOf(b[0], b[1], b[2], last.toByte())).hostAddress ?: continue
            pool.execute { probeMoonraker(ip, pool) }
        }
        pool.shutdown()
    }

    private fun probeMoonraker(ip: String, pool: ExecutorService) {
        try {
            // most addresses are nobody, or somebody without this port open: they drop out here, quickly
            Socket().use { it.connect(InetSocketAddress(ip, 7125), 400) }
            val url = "http://$ip:7125"
            val (code, body) = get("$url/server/info") ?: return
            val moonraker = (code == 200 && body.contains("moonraker_version")) || (code == 401 && body.contains("Unauthorized"))
            if (!moonraker) return
            val name = get("$url/printer/info")?.takeIf { it.first == 200 }?.let {
                runCatching { JSONObject(it.second).getJSONObject("result").optString("hostname") }.getOrNull()
            }?.takeIf { it.isNotBlank() } ?: ip
            main.post { if (sweep === pool && found.none { it.url == url }) found.add(FoundPrinter(name, HostType.Moonraker, url)) }
        } catch (_: Exception) {
        }
    }

    private fun get(url: String): Pair<Int, String>? = try {
        val c = URL(url).openConnection() as HttpURLConnection
        c.connectTimeout = 1500; c.readTimeout = 2500
        try {
            val code = c.responseCode
            code to ((if (code in 200..299) c.inputStream else c.errorStream)?.bufferedReader()?.use { it.readText().take(4000) } ?: "")
        } finally { c.disconnect() }
    } catch (_: Exception) { null }

    private fun pump() {
        if (resolving) return
        val (info, type) = queue.poll() ?: return
        resolving = true
        val done = { main.post { resolving = false; pump() } }
        runCatching {
            @Suppress("DEPRECATION")
            nsd.resolveService(info, object : NsdManager.ResolveListener {
                override fun onResolveFailed(i: NsdServiceInfo, errorCode: Int) { done() }
                override fun onServiceResolved(i: NsdServiceInfo) {
                    @Suppress("DEPRECATION") val addr = i.host
                    if (addr != null) {
                        val host = if (addr is Inet4Address) addr.hostAddress else "[${addr.hostAddress?.substringBefore('%')}]"
                        val path = i.attributes["path"]?.toString(Charsets.UTF_8)?.trim('/')?.takeIf { it.isNotEmpty() }?.let { "/$it" } ?: ""
                        val url = "http://$host" + (if (i.port == 80 || i.port <= 0) "" else ":${i.port}") + path
                        main.post {
                            found.removeAll { it.url == url }
                            found.add(FoundPrinter(i.serviceName, type, url))
                        }
                    }
                    done()
                }
            })
        }.onFailure { done() }
    }
}
