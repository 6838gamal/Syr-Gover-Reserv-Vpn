package gamalsolutions.syria.syrgovervpn

import android.content.Context
import android.os.SystemClock
import kotlinx.coroutines.*

/**
 * مراقب دوري (كل 30 ثانية) يتحقق من:
 * - هل الخدمة حية؟ (MyVpnService.isRunning)
 * - هل النفق في حالة UP؟ (MyVpnService.currentTunnelState)
 * - هل هناك اتصال إنترنت؟
 * - مدة التشغيل (uptime)
 *
 * يسجل كل شيء في VpnLogger.state() و VpnLogger.network()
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

        // اختبر الاتصال بالإنترنت
        testConnectivity()
    }

    /**
     * اختبار اتصال بسيط بـ DNS عبر Socket (لا يحتاج مكتبات خارجية)
     */
    private fun testConnectivity() {
        val t0 = SystemClock.elapsedRealtime()
        try {
            val socket = java.net.Socket()
            socket.connect(java.net.InetSocketAddress("1.1.1.1", 53), 3000)
            socket.close()
            val elapsed = SystemClock.elapsedRealtime() - t0
            VpnLogger.network(TAG, "CONNECTIVITY OK: 1.1.1.1:53 reachable in ${elapsed}ms")
        } catch (e: Throwable) {
            val elapsed = SystemClock.elapsedRealtime() - t0
            VpnLogger.network(
                TAG,
                "CONNECTIVITY FAIL: 1.1.1.1:53 unreachable after ${elapsed}ms (${e.javaClass.simpleName})"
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
