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
 * ✅ الإصلاحات:
 *  - استبعاد شبكات VPN من NetworkRequest (لأن Monitor يراقب الشبكة الحقيقية)
 *  - logCurrentState يستبعد VPN
 *  - @Volatile للحقول المشتركة
 *  - debounce ذكي (يسمح بالتغييرات المهمة فوراً)
 *  - stop() آمن إذا cm == null
 *  - onCapabilitiesChanged يسجل lastValidated/lastUnmetered بشكل صحيح
 */
class NetworkMonitor(private val context: Context) {

    private val TAG = "NetworkMonitor"
    private var cm: ConnectivityManager? = null
    private var callback: ConnectivityManager.NetworkCallback? = null

    @Volatile private var lastNetworkType: String = "unknown"
    @Volatile private var lastConnected: Boolean = false

    // ✅ debounce لـ CAPS CHANGED
    @Volatile private var lastCapsHash: Int = 0
    @Volatile private var lastCapsEmitMs: Long = 0L
    private val CAPS_MIN_INTERVAL_MS = 3_000L  // 3 ثوانٍ بين كل سجلين متتاليين

    // ✅ تتبع آخر خصائص مسجلة (لتجنب التكرار)
    @Volatile private var lastDownKbps: Int = -1
    @Volatile private var lastUpKbps: Int = -1
    @Volatile private var lastValidated: Boolean = false
    @Volatile private var lastUnmetered: Boolean = false

    fun start() {
        if (cm != null) return
        cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        if (cm == null) {
            VpnLogger.error(TAG, "ConnectivityManager unavailable")
            return
        }

        val request = NetworkRequest.Builder()
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .removeCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)  // ✅ استبعد VPN
            .build()

        callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                // ✅ تجاهل VPN صراحةً (احتياطي)
                val caps = try {
                    cm?.getNetworkCapabilities(network)
                } catch (_: Throwable) { null }
                if (caps?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true) {
                    Log.d(TAG, "onAvailable: VPN network — ignoring")
                    return
                }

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
                lastValidated = false
                lastUnmetered = false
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
                // ✅ تجاهل VPN صراحةً
                if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) {
                    Log.d(TAG, "onCapabilitiesChanged: VPN network — ignoring")
                    return
                }

                val now = SystemClock.elapsedRealtime()
                val info = describeNetwork(network, caps)

                val validated = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
                val unmetered = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)

                // ✅ حساب hash من الخصائص المهمة فقط
                val hash = buildString {
                    append(info.type).append('|')
                    append(caps.linkDownstreamBandwidthKbps).append('|')
                    append(caps.linkUpstreamBandwidthKbps).append('|')
                    append(validated).append('|')
                    append(unmetered)
                }.hashCode()

                // ✅ تجاهل إذا نفس الخصائص تماماً
                if (hash == lastCapsHash) {
                    return
                }

                // ✅ التغييرات المهمة (validated/unmetered) تُسجَّل فوراً
                val importantChanged = (validated != lastValidated) || (unmetered != lastUnmetered)

                // ✅ debounce فقط للتغييرات غير المهمة (bandwidth)
                if (!importantChanged && lastCapsEmitMs != 0L &&
                    (now - lastCapsEmitMs) < CAPS_MIN_INTERVAL_MS
                ) {
                    return
                }

                lastCapsHash = hash
                lastCapsEmitMs = now
                lastDownKbps = caps.linkDownstreamBandwidthKbps
                lastUpKbps = caps.linkUpstreamBandwidthKbps
                lastValidated = validated
                lastUnmetered = unmetered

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
            val cmLocal = cm
            val cbLocal = callback
            if (cmLocal != null && cbLocal != null) {
                cmLocal.registerNetworkCallback(request, cbLocal)
                VpnLogger.log(TAG, "NetworkMonitor started")
                logCurrentState("initial")
            } else {
                VpnLogger.error(TAG, "registerNetworkCallback skipped: cm or callback is null")
            }
        } catch (e: Throwable) {
            VpnLogger.error(TAG, "registerNetworkCallback failed", e)
        }
    }

    fun stop() {
        try {
            val cb = callback
            val cmLocal = cm
            if (cb != null && cmLocal != null) {
                cmLocal.unregisterNetworkCallback(cb)
            }
            callback = null
            cm = null
            VpnLogger.log(TAG, "NetworkMonitor stopped")
        } catch (e: Throwable) {
            VpnLogger.error(TAG, "unregisterNetworkCallback failed", e)
            callback = null
            cm = null
        }
    }

    /**
     * يصف الشبكة الحالية: النوع + السرعة + الإضافات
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
     * يسجل الحالة الحالية مرة واحدة (مع استبعاد VPN)
     */
    fun logCurrentState(label: String) {
        try {
            val cmLocal = cm ?: return

            // ✅ ابحث عن شبكة غير VPN
            val active = cmLocal.allNetworks.firstOrNull { n ->
                val c = cmLocal.getNetworkCapabilities(n)
                c != null &&
                    !c.hasTransport(NetworkCapabilities.TRANSPORT_VPN) &&
                    c.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            } ?: run {
                VpnLogger.network(TAG, "[$label] NO NON-VPN ACTIVE NETWORK")
                return
            }

            val c = cmLocal.getNetworkCapabilities(active)
            val type = when {
                c?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true -> "Wi-Fi"
                c?.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) == true -> "Cellular"
                c?.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) == true -> "Ethernet"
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
