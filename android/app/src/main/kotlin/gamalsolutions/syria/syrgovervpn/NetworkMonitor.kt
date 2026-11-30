package gamalsolutions.syria.syrgovervpn

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import android.os.SystemClock
import android.util.Log

/**
 * يراقب تغييرات الشبكة ويسجلها في VpnLogger.network()
 * - نوع الشبكة (Wi-Fi / Cellular / Ethernet)
 * - حالة الاتصال (متصل / غير متصل)
 * - سرعة تقديرية (عبر NetworkCapabilities)
 *
 * ✅ إصلاح: onCapabilitiesChanged يُطلق أحداثاً متكررة حتى لو لم تتغير الخصائص.
 *    نضيف debounce زمني (3 ثوانٍ) + مقارنة hash للخصائص لتجنب السجلات المتكررة
 *    والأحداث غير الضرورية التي قد تُسبب kick() في Dart.
 */
class NetworkMonitor(private val context: Context) {

    private val TAG = "NetworkMonitor"
    private var cm: ConnectivityManager? = null
    private var callback: ConnectivityManager.NetworkCallback? = null
    private var lastNetworkType: String = "unknown"
    private var lastConnected: Boolean = false

    // ✅ debounce لـ CAPS CHANGED
    private var lastCapsHash: Int = 0
    private var lastCapsEmitMs: Long = 0L
    private val CAPS_MIN_INTERVAL_MS = 3_000L  // 3 ثوانٍ بين كل سجلين متتاليين

    // ✅ تتبع آخر خصائص مسجلة (لتجنب التكرار)
    private var lastDownKbps: Int = -1
    private var lastUpKbps: Int = -1
    private var lastValidated: Boolean = false
    private var lastUnmetered: Boolean = false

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
                lastNetworkType = info.type
                VpnLogger.network(TAG, "NETWORK AVAILABLE: ${info.type} | ${info.down}")
                logCurrentState("onAvailable")

                // ✅ إعادة تعيين debounce عند تغيّر الشبكة الحقيقي
                lastCapsHash = 0
                lastCapsEmitMs = 0L
                lastDownKbps = -1
                lastUpKbps = -1
            }

            override fun onLost(network: Network) {
                lastConnected = false
                VpnLogger.network(TAG, "NETWORK LOST: id=${network.hashCode()}")
                logCurrentState("onLost")

                // ✅ إعادة تعيين debounce
                lastCapsHash = 0
                lastCapsEmitMs = 0L
            }

            override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
                val now = SystemClock.elapsedRealtime()
                val info = describeNetwork(network, caps)

                // ✅ حساب hash من الخصائص المهمة فقط
                val hash = buildString {
                    append(info.type).append('|')
                    append(caps.linkDownstreamBandwidthKbps).append('|')
                    append(caps.linkUpstreamBandwidthKbps).append('|')
                    append(caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)).append('|')
                    append(caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED))
                }.hashCode()

                // ✅ تجاهل إذا نفس الخصائص تماماً
                if (hash == lastCapsHash) {
                    return
                }

                // ✅ تجاهل إذا مرّ أقل من 3 ثوانٍ (debounce)
                if (lastCapsEmitMs != 0L && (now - lastCapsEmitMs) < CAPS_MIN_INTERVAL_MS) {
                    // سجّل فقط على مستوى debug (لا يظهر في السجلات العادية)
                    return
                }

                lastCapsHash = hash
                lastCapsEmitMs = now
                lastDownKbps = caps.linkDownstreamBandwidthKbps
                lastUpKbps = caps.linkUpstreamBandwidthKbps
                lastValidated = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
                lastUnmetered = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)

                VpnLogger.network(
                    TAG,
                    "CAPS CHANGED: ${info.type} | down=${info.down} up=${info.up} ${info.extras}"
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
     * يصف الشبكة الحالية: النوع + السرعة + الإضافات
     * ✅ إرجاع data class بدلاً من Triple (أوضح وأسهل في القراءة)
     */
    private data class NetworkInfo(
        val type: String,
        val down: String,
        val up: String,
        val extras: String
    )

    private fun describeNetwork(
        network: Network,
        caps: NetworkCapabilities? = null
    ): NetworkInfo {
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
        }.trim()

        return NetworkInfo(type, down, up, extras)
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
