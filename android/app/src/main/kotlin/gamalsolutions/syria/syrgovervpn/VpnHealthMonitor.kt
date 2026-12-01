package gamalsolutions.syria.syrgovervpn

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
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
 * ✅ إصلاح حرج: نستخدم Network.getSocketFactory() بدلاً من Socket() + bindSocket()
 *    لأن bindSocket() قد يفشل بصمت (SocketTimeoutException مع IP النفق 10.8.0.5).
 *    Network.getSocketFactory().createSocket() يضمن أن الـ Socket يمر عبر
 *    الشبكة الحقيقية (Wi-Fi) وليس النفق.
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

    // ✅ تتبع فشل الاتصال المتتالي (لتجنب الإنذارات الكاذبة)
    private var consecutiveConnectivityFails = 0
    private val maxConnectivityFails = 3  // 3 دورات = 90 ثانية قبل إعلان فشل حقيقي

    // ✅ خوادم DNS متعددة للاختبار (fallback)
    private val dnsServers = listOf(
        "1.1.1.1" to 53,       // Cloudflare
        "8.8.8.8" to 53,       // Google
        "9.9.9.9" to 53,       // Quad9
        "208.67.222.222" to 53 // OpenDNS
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

        // سجل تغيير الحالة فقط عند التغيّر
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

        // سجل كل دورة في network (مفصل)
        val uptimeStr = formatDuration(uptimeMs)
        val memInfo = getMemoryInfo()
        VpnLogger.network(
            TAG,
            "PROBE: running=$running tunnel=$tunnelState uptime=$uptimeStr mem=$memInfo"
        )

        // ✅ اختبر الاتصال بالإنترنت عبر الشبكة الحقيقية (مع socketFactory)
        if (running && tunnelState == "UP") {
            testConnectivity()
        }
    }

    /**
     * اختبار اتصال بـ DNS عبر Socket مع ربط بالشبكة الحقيقية.
     *
     * ✅ الحل النهائي: نستخدم Network.getSocketFactory().createSocket()
     *    بدلاً من Socket() + bindSocket().
     *
     *    السبب: bindSocket() قد يفشل بصمت، مما يجعل الـ Socket يمر عبر
     *    النفق (10.8.0.5) بدلاً من Wi-Fi → SocketTimeoutException.
     *
     *    Network.getSocketFactory() يضمن أن الـ Socket يمر عبر الشبكة
     *    الحقيقية (Wi-Fi) مباشرة — بدون أي التباس.
     */
    private fun testConnectivity() {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        if (cm == null) {
            VpnLogger.network(TAG, "CONNECTIVITY SKIP: ConnectivityManager unavailable")
            return
        }

        val activeNetwork: Network = cm.activeNetwork ?: run {
            VpnLogger.network(TAG, "CONNECTIVITY SKIP: no active network")
            return
        }

        // ✅ جرب خوادم DNS متعددة — أول نجاح يكفي
        for ((host, port) in dnsServers) {
            val t0 = SystemClock.elapsedRealtime()
            var socket: Socket? = null
            try {
                // ✅ الحل: Network.getSocketFactory() يضمن المرور عبر الشبكة الحقيقية
                socket = activeNetwork.socketFactory.createSocket() as Socket
                socket.connect(InetSocketAddress(host, port), 3000)
                socket.close()
                socket = null

                val elapsed = SystemClock.elapsedRealtime() - t0
                consecutiveConnectivityFails = 0  // ✅ نجاح → إعادة تعيين العداد
                VpnLogger.network(
                    TAG,
                    "CONNECTIVITY OK: $host:$port reachable in ${elapsed}ms (via real network, socketFactory)"
                )
                return  // نجاح — لا حاجة لتجربة خوادم أخرى
            } catch (e: Throwable) {
                val elapsed = SystemClock.elapsedRealtime() - t0
                try { socket?.close() } catch (_: Throwable) {}
                VpnLogger.network(
                    TAG,
                    "CONNECTIVITY TRY FAIL: $host:$port unreachable after ${elapsed}ms (${e.javaClass.simpleName}: ${e.message})"
                )
                // جرب الخادم التالي
            }
        }

        // ✅ كل الخوادم فشلت — سجل الإنذار مع العداد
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
