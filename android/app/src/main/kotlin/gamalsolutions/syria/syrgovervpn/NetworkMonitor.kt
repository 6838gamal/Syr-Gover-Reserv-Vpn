package gamalsolutions.syria.syrgovervpn

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import android.util.Log

/**
 * يراقب تغييرات الشبكة ويسجلها في VpnLogger.network()
 * - نوع الشبكة (Wi-Fi / Cellular / Ethernet)
 * - حالة الاتصال (متصل / غير متصل)
 * - سرعة تقديرية (عبر NetworkCapabilities)
 */
class NetworkMonitor(private val context: Context) {

    private val TAG = "NetworkMonitor"
    private var cm: ConnectivityManager? = null
    private var callback: ConnectivityManager.NetworkCallback? = null
    private var lastNetworkType: String = "unknown"
    private var lastConnected: Boolean = false

    fun start() {
        if (cm != null) return
        cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        if (cm == null) {
            VpnLogger.error(TAG, "ConnectivityManager unavailable")
            return
        }

        val request = NetworkRequest.Builder()
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .build()

        callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                val info = describeNetwork(network)
                lastConnected = true
                lastNetworkType = info.first
                VpnLogger.network(TAG, "NETWORK AVAILABLE: ${info.first} | ${info.second}")
                logCurrentState("onAvailable")
            }

            override fun onLost(network: Network) {
                lastConnected = false
                VpnLogger.network(TAG, "NETWORK LOST: id=${network.hashCode()}")
                logCurrentState("onLost")
            }

            override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
                val info = describeNetwork(network, caps)
                VpnLogger.network(
                    TAG,
                    "CAPS CHANGED: ${info.first} | down=${info.second} up=${info.third}"
                )
            }

            override fun onUnavailable() {
                VpnLogger.network(TAG, "NETWORK UNAVAILABLE (no suitable network)")
            }
        }

        try {
            cm!!.registerNetworkCallback(request, callback!!)
            VpnLogger.log(TAG, "NetworkMonitor started")
            logCurrentState("initial")
        } catch (e: Throwable) {
            VpnLogger.error(TAG, "registerNetworkCallback failed", e)
        }
    }

    fun stop() {
        try {
            callback?.let { cm?.unregisterNetworkCallback(it) }
            callback = null
            cm = null
            VpnLogger.log(TAG, "NetworkMonitor stopped")
        } catch (e: Throwable) {
            VpnLogger.error(TAG, "unregisterNetworkCallback failed", e)
        }
    }

    /**
     * يصف الشبكة الحالية: النوع + السرعة التقديرية
     */
    private fun describeNetwork(
        network: Network,
        caps: NetworkCapabilities? = null
    ): Triple<String, String, String> {
        val c = caps ?: try {
            cm?.getNetworkCapabilities(network)
        } catch (_: Throwable) { null }

        val type = when {
            c?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true -> "Wi-Fi"
            c?.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) == true -> "Cellular"
            c?.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) == true -> "Ethernet"
            c?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true -> "VPN"
            c?.hasTransport(NetworkCapabilities.TRANSPORT_BLUETOOTH) == true -> "Bluetooth"
            else -> "Other"
        }

        val down = c?.linkDownstreamBandwidthKbps?.let { "$it Kbps" } ?: "?"
        val up = c?.linkUpstreamBandwidthKbps?.let { "$it Kbps" } ?: "?"

        // معلومات إضافية
        val extras = buildString {
            if (c?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true) {
                append("validated ")
            }
            if (c?.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED) == true) {
                append("unmetered ")
            }
        }

        return Triple(type, down, up + " " + extras)
    }

    /**
     * يسجل الحالة الحالية مرة واحدة
     */
    fun logCurrentState(label: String) {
        try {
            val active = cm?.activeNetwork ?: run {
                VpnLogger.network(TAG, "[$label] NO ACTIVE NETWORK")
                return
            }
            val c = cm?.getNetworkCapabilities(active)
            val type = when {
                c?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true -> "Wi-Fi"
                c?.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) == true -> "Cellular"
                c?.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) == true -> "Ethernet"
                c?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true -> "VPN"
                else -> "Other"
            }
            val validated = c?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true
            val metered = c?.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED) != true
            VpnLogger.network(
                TAG,
                "[$label] active=$type validated=$validated metered=$metered"
            )
        } catch (e: Throwable) {
            VpnLogger.error(TAG, "logCurrentState failed", e)
        }
    }
}
