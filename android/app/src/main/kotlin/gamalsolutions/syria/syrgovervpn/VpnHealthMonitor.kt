package gamalsolutions.syria.syrgovervpn

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.SystemClock
import kotlinx.coroutines.*
import java.net.InetSocketAddress
import java.net.Socket

/**
 * مراقب دوري (كل 30 ثانية) يتحقق من:
 * - هل الخدمة حية؟ (MyVpnService.isRunning)
 * - هل النفق في حالة UP؟ (MyVpnService.currentTunnelState)
 * - هل هناك اتصال إنترنت؟ (عبر الشبكة الحقيقية، ليس عبر النفق)
 * - مدة التشغيل (uptime)
 *
 * ✅ إصلاح: عند tunnel=DOWN && running=true && lastArgs != null
 *    نُطلق reconnect() (مع throttle 30s) لإعادة الاتصال تلقائيًا.
 */
class VpnHealthMonitor(
    private val context: Context,
    private val networkMonitor: NetworkMonitor
) {

    private val TAG = "VpnHealth"
    private var job: Job? = null
    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())

    private var lastState: String = "unknown"
    private var lastRunning: Boolean = false
    private var startTimeMs: Long = 0

    private var consecutiveConnectivityFails = 0
    private val maxConnectivityFails = 3

    // ✅ جديد: throttle لإعادة الاتصال
    private var lastReconnectAttemptMs: Long = 0
    private val reconnectThrottleMs: Long = 30_000L

    private val dnsServers = listOf(
        "1.1.1.1" to 53,
        "8.8.8.8" to 53,
        "9.9.9.9" to 53,
        "208.67.222.222" to 53
    )

    fun start(intervalMs: Long = 30_000L) {
        if (job != null) return
        startTimeMs = SystemClock.elapsedRealtime()
        VpnLogger.log(TAG, "Health monitor started (interval=${intervalMs}ms)")

        job = scope.launch {
            while (isActive) {
                try {
                    probe()
                } catch (e: Throwable) {
                    VpnLogger.error(TAG, "probe failed", e)
                }
                delay(intervalMs)
            }
        }
    }

    fun stop() {
        job?.cancel()
        job = null
        VpnLogger.log(TAG, "Health monitor stopped")
    }

    private fun probe() {
        val running = MyVpnService.isRunning
        val tunnelState = MyVpnService.currentTunnelState.name
        val uptimeMs = if (running && startTimeMs > 0) {
            SystemClock.elapsedRealtime() - startTimeMs
        } else 0L

        val stateKey = "$running|$tunnelState"
        if (stateKey != lastState) {
            val prev = lastState
            lastState = stateKey
            VpnLogger.state(
                previous = prev,
                current = "running=$running tunnel=$tunnelState",
                reason = "periodic-probe"
            )
        }
        lastRunning = running

        val uptimeStr = formatDuration(uptimeMs)
        val memInfo = getMemoryInfo()
        VpnLogger.network(
            TAG,
            "PROBE: running=$running tunnel=$tunnelState uptime=$uptimeStr mem=$memInfo"
        )

        // ✅ جديد: كشف النفق الساقط مع خدمة حية → إعادة اتصال
        if (running && tunnelState == "DOWN") {
            maybeReconnect()
            return
        }

        if (running && tunnelState == "UP") {
            testConnectivity()
        }
    }

    // ✅ جديد: إعادة الاتصال عند سقوط النفق
    private fun maybeReconnect() {
        val svc = MyVpnService.getInstance()
        if (svc == null) {
            VpnLogger.log(TAG, "maybeReconnect: service instance is null — skip")
            return
        }

        // ✅ لا تُعيد الاتصال إذا كانت الخدمة في حالة قطع يدوي/سحب صلاحية
        //    (نعتمد على isRunning + lastArgs != null كإشارة كافية)
        val hasArgs = try {
            svc.hasLastArgs()
        } catch (_: Throwable) { false }

        if (!hasArgs) {
            VpnLogger.log(TAG, "maybeReconnect: no lastArgs — skip (manual stop?)")
            return
        }

        val now = SystemClock.elapsedRealtime()
        if (now - lastReconnectAttemptMs < reconnectThrottleMs) {
            VpnLogger.log(
                TAG,
                "maybeReconnect: throttled (${now - lastReconnectAttemptMs}ms < ${reconnectThrottleMs}ms)"
            )
            return
        }

        lastReconnectAttemptMs = now
        VpnLogger.log(TAG, "maybeReconnect: tunnel=DOWN while running=true — triggering reconnect")
        VpnLogger.state(
            previous = "running=true tunnel=DOWN",
            current = "reconnect-requested",
            reason = "VpnHealthMonitor/maybeReconnect"
        )

        try {
            // ✅ استخدم reconnect() مباشرة (يعيد الاتصال بـ lastArgs)
            //    أو kick() (الذي يستدعي reconnect داخليًا)
            svc.reconnect()
        } catch (e: Throwable) {
            VpnLogger.error(TAG, "maybeReconnect: reconnect failed", e)
        }
    }

    private fun testConnectivity() {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        if (cm == null) {
            VpnLogger.network(TAG, "CONNECTIVITY SKIP: ConnectivityManager unavailable")
            return
        }

        val realNetwork: Network? = findNonVpnNetwork(cm)
        if (realNetwork == null) {
            VpnLogger.network(TAG, "CONNECTIVITY SKIP: no non-VPN network found")
            return
        }

        for ((host, port) in dnsServers) {
            val t0 = SystemClock.elapsedRealtime()
            var socket: Socket? = null
            try {
                socket = realNetwork.socketFactory.createSocket() as Socket
                socket.connect(InetSocketAddress(host, port), 3000)
                socket.close()
                socket = null

                val elapsed = SystemClock.elapsedRealtime() - t0
                consecutiveConnectivityFails = 0
                VpnLogger.network(
                    TAG,
                    "CONNECTIVITY OK: $host:$port reachable in ${elapsed}ms (via real network, non-VPN)"
                )
                return
            } catch (e: Throwable) {
                val elapsed = SystemClock.elapsedRealtime() - t0
                try { socket?.close() } catch (_: Throwable) {}
                VpnLogger.network(
                    TAG,
                    "CONNECTIVITY TRY FAIL: $host:$port unreachable after ${elapsed}ms (${e.javaClass.simpleName}: ${e.message})"
                )
            }
        }

        consecutiveConnectivityFails++
        if (consecutiveConnectivityFails >= maxConnectivityFails) {
            VpnLogger.network(
                TAG,
                "CONNECTIVITY FAIL: all DNS servers unreachable ($consecutiveConnectivityFails consecutive failures) — real outage"
            )
        } else {
            VpnLogger.network(
                TAG,
                "CONNECTIVITY WARN: all DNS servers unreachable (attempt $consecutiveConnectivityFails/$maxConnectivityFails) — waiting"
            )
        }
    }

    private fun findNonVpnNetwork(cm: ConnectivityManager): Network? {
        return try {
            val networks = cm.allNetworks
            for (network in networks) {
                val caps = cm.getNetworkCapabilities(network) ?: continue
                if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) {
                    continue
                }
                if (!caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) {
                    continue
                }
                if (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) ||
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
                ) {
                    return network
                }
            }
            null
        } catch (e: Throwable) {
            VpnLogger.error(TAG, "findNonVpnNetwork failed", e)
            null
        }
    }

    private fun getMemoryInfo(): String {
        return try {
            val rt = Runtime.getRuntime()
            val usedMb = (rt.totalMemory() - rt.freeMemory()) / (1024 * 1024)
            val maxMb = rt.maxMemory() / (1024 * 1024)
            "${usedMb}/${maxMb}MB"
        } catch (_: Throwable) { "?" }
    }

    private fun formatDuration(ms: Long): String {
        if (ms <= 0) return "0s"
        val s = ms / 1000
        val h = s / 3600
        val m = (s % 3600) / 60
        val sec = s % 60
        return buildString {
            if (h > 0) append("${h}h")
            if (m > 0) append("${m}m")
            append("${sec}s")
        }
    }
}
