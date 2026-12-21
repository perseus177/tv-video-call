package sk.videohovor.tv

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import java.net.Inet4Address

/**
 * Stav siete do logu (NFR9): káblom / Wi-Fi / VPN, adresy a či beží Tailscale.
 * Zapíše sa po otvorení appky, pri každej zmene a na začiatku a konci hovoru.
 */
object NetMonitor {
    private const val SETTLE_MS = 500L

    private val handler by lazy { Handler(HandlerThread("net-monitor").apply { start() }.looper) }
    private var cm: ConnectivityManager? = null
    private var callback: ConnectivityManager.NetworkCallback? = null
    /** Naposledy zapísaný stav (len vlákno net-monitor). */
    private var lastLogged: Map<String, Any?>? = null

    fun start(context: Context) {
        if (callback != null) return
        val c = context.applicationContext.getSystemService(ConnectivityManager::class.java) ?: return
        cm = c
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) = changed()
            override fun onLost(network: Network) = changed()
            override fun onLinkPropertiesChanged(network: Network, lp: LinkProperties) = changed()
        }
        // predvolená požiadavka VPN vynecháva — Tailscale ale treba vidieť
        val req = NetworkRequest.Builder().removeCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN).build()
        runCatching { c.registerNetworkCallback(req, cb) }
            .onSuccess { callback = cb }
            .onFailure { DiagLog.w("NET", "net_monitor_failed", mapOf("error" to it.toString())) }
        handler.post { lastLogged = null }
        changed()
    }

    fun stop() {
        callback?.let { cb -> runCatching { cm?.unregisterNetworkCallback(cb) } }
        callback = null
        handler.removeCallbacks(logIfChanged)
    }

    /** Zapíše stav hneď, aj keď sa nezmenil (začiatok / koniec hovoru). */
    fun snapshot(why: String) {
        if (cm == null) return
        val id = DiagLog.callId
        handler.post { DiagLog.i("NET", "net_snapshot", mapOf("why" to why, "forCall" to id) + read() + signal()) }
    }

    private fun changed() {
        handler.removeCallbacks(logIfChanged)
        handler.postDelayed(logIfChanged, SETTLE_MS) // zmeny chodia v dávkach
    }

    private val logIfChanged = Runnable {
        val now = read()
        if (now != lastLogged) {
            lastLogged = now
            DiagLog.i("NET", "net_state", now)
        }
    }

    @Suppress("DEPRECATION") // allNetworks: jednorazový prehľad, nahradiť netreba
    private fun read(): Map<String, Any?> = runCatching {
        val c = cm ?: return emptyMap()
        var tailscale = false
        val nets = c.allNetworks.mapNotNull { n ->
            val caps = c.getNetworkCapabilities(n) ?: return@mapNotNull null
            val lp = c.getLinkProperties(n) ?: return@mapNotNull null
            val v4 = lp.linkAddresses.map { it.address }.filterIsInstance<Inet4Address>()
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) && v4.any { isTailscale(it.address) }) tailscale = true
            "${kind(caps)} ${lp.interfaceName} ${v4.joinToString(",") { it.hostAddress ?: "?" }}"
        }.sorted()
        mapOf<String, Any?>(
            "tailscale" to tailscale,
            "active" to c.getNetworkCapabilities(c.activeNetwork)?.let { kind(it) },
            "nets" to nets.joinToString(" | "),
        )
    }.getOrElse { mapOf("error" to it.toString()) }

    /** Sila Wi-Fi signálu (dBm) — mení sa stále, preto nie je v [read]. */
    @Suppress("DEPRECATION")
    private fun signal(): Map<String, Any?> = runCatching {
        if (Build.VERSION.SDK_INT < 29) return emptyMap()
        val c = cm ?: return emptyMap()
        val s = c.allNetworks.mapNotNull { c.getNetworkCapabilities(it) }
            .firstOrNull {
                it.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) && !it.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
            }?.signalStrength
        if (s == null || s == NetworkCapabilities.SIGNAL_STRENGTH_UNSPECIFIED) emptyMap() else mapOf("wifiDbm" to s)
    }.getOrDefault(emptyMap())

    private fun kind(c: NetworkCapabilities) = when {
        c.hasTransport(NetworkCapabilities.TRANSPORT_VPN) -> "vpn"
        c.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "ethernet"
        c.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "wifi"
        else -> "other"
    }

    /** Rozsah Tailscale 100.64.0.0/10. */
    internal fun isTailscale(a: ByteArray) =
        a.size == 4 && a[0].toInt() == 100 && (a[1].toInt() and 0xC0) == 0x40
}
