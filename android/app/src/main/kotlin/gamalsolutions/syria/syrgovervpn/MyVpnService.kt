package gamalsolutions.syria.syrgovervpn

import android.Manifest
import android.app.*
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.graphics.BitmapFactory
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.VpnService
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.wireguard.android.backend.GoBackend
import com.wireguard.android.backend.Tunnel
import com.wireguard.config.Config
import kotlinx.coroutines.*
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

// ==================================================================
// NotificationErrorLogger
// ==================================================================
object NotificationErrorLogger {
    private const val TAG = "NOTIF_LOG"
    private const val FILE_NAME = "notification_errors.log"
    private const val MAX_SIZE = 512 * 1024

    private val fmt = java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", java.util.Locale.US)
    private val wgKeyRegex = Regex("[A-Za-z0-9+/]{43}=")

    private fun sanitize(input: String): String = input.replace(wgKeyRegex, "***REDACTED***")

    fun log(context: Context, stage: String, error: Throwable? = null, extra: String? = null) {
        val rawMsg = buildString {
            append("[${fmt.format(java.util.Date())}]")
            append(" [$stage] ")
            append(error?.message ?: "no-exception")
            if (!extra.isNullOrBlank()) append(" | ").append(extra)
            error?.stackTraceToString()?.let { append("\n").append(it) }
        }
        val msg = sanitize(rawMsg)
        Log.e(TAG, msg, error)

        // ✅ كتابة غير متزامنة لتجنب I/O blocking
        try {
            val app = context.applicationContext as? MyVpnApp
            val ioScope = app?.ioScope
            if (ioScope != null) {
                ioScope.launch {
                    try {
                        val f = java.io.File(context.filesDir, FILE_NAME)
                        if (f.exists() && f.length() > MAX_SIZE) f.delete()
                        f.appendText(msg + "\n")
                    } catch (_: Throwable) {}
                }
            } else {
                val f = java.io.File(context.filesDir, FILE_NAME)
                if (f.exists() && f.length() > MAX_SIZE) f.delete()
                f.appendText(msg + "\n")
            }
        } catch (_: Throwable) {}

        try { VpnLogger.error("NotificationErrorLogger.$stage", msg, error) } catch (_: Throwable) {}
        try { VpnStateBus.emit("notification_error", msg) } catch (_: Throwable) {}
    }

    fun readAll(context: Context): String = try {
        java.io.File(context.filesDir, FILE_NAME).readText()
    } catch (_: Throwable) { "" }

    fun clear(context: Context) {
        try { java.io.File(context.filesDir, FILE_NAME).delete() } catch (_: Throwable) {}
    }
}

// ==================================================================
// MyVpnService
// ==================================================================
class MyVpnService : VpnService() {

    companion object {
        private const val TAG = "VPN_TAG"
        private const val CHANNEL_ID = "vpn_channel_v2"
        private const val NOTIF_ID = 1001

        private const val ACTION_CONNECT = "connect"
        private const val ACTION_DISCONNECT = "disconnect"
        private const val ACTION_KICK = "kick"

        const val ACTION_START = ACTION_CONNECT
        const val ACTION_STOP  = ACTION_DISCONNECT
        const val ACTION_RESTART = ACTION_KICK

        private const val MAX_AUTO_RECONNECT = 3
        private const val KICK_MIN_INTERVAL_MS = 2_000L
        private const val WAKELOCK_TIMEOUT_MS = 10 * 60 * 1000L
        private const val SAFETY_NET_INTERVAL_MS = 2 * 60 * 1000L

        // Heartbeat: كل 30 ثانية
        private const val HEARTBEAT_INTERVAL_MS = 30_000L
        private const val HEARTBEAT_REQ_CODE = 9999

        // ✅ ثوابت جديدة للتحقق من establish() والفحص عبر النفق
        private const val TUNNEL_PROBE_TIMEOUT_MS = 3000
        private const val ESTABLISH_WAIT_MS = 2000
        private const val ESTABLISH_POLL_INTERVAL_MS = 100L

        // ✅ DNS احتياطي متعدد
        private const val DEFAULT_DNS = "1.1.1.1, 8.8.8.8"

        @Volatile
        var isRunning: Boolean = false
            private set

        @Volatile
        var appContext: Context? = null
            private set

        @Volatile
        var currentTunnelState: Tunnel.State = Tunnel.State.DOWN
            private set

        @Volatile
        var tunnelUpTimeMs: Long = 0L
            private set

        private val kickCounter = AtomicInteger(0)
        @Volatile private var lastKickCaller: String = "(none)"
        @Volatile private var lastKickAtMs: Long = 0L
        private val kickLock = Any()

        fun getKickStats(): Map<String, Any?> = mapOf(
            "kickCount" to kickCounter.get(),
            "lastKickCaller" to lastKickCaller,
            "lastKickAtMs" to lastKickAtMs,
            "tunnelUpTimeMs" to tunnelUpTimeMs
        )

        internal fun setTunnelState(state: Tunnel.State) {
            currentTunnelState = state
            if (state == Tunnel.State.UP) {
                tunnelUpTimeMs = SystemClock.elapsedRealtime()
            } else if (state == Tunnel.State.DOWN) {
                tunnelUpTimeMs = 0L
            }
        }

        @Volatile
        private var instance: MyVpnService? = null

        internal fun getInstance(): MyVpnService? = instance

        fun start(ctx: Context, args: Map<String, Any>) {
            Log.d(TAG, "MyVpnService.start args=${args.keys}")
            VpnLogger.log(TAG, "MyVpnService.start args=${args.keys}")

            val i = Intent(ctx, MyVpnService::class.java).apply {
                action = ACTION_CONNECT
                args.forEach { (k, v) ->
                    when (v) {
                        is String -> putExtra(k, v)
                        is Int -> putExtra(k, v)
                        is Long -> putExtra(k, v)
                        is Boolean -> putExtra(k, v)
                        else -> Log.w(TAG, "skip extra $k: unsupported type ${v::class}")
                    }
                }
            }
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    if (AppLifecycle.isForeground) {
                        Log.d(TAG, "startService (app in foreground)")
                        VpnLogger.log(TAG, "startService (app in foreground)")
                        ctx.startService(i)
                    } else {
                        Log.d(TAG, "startForegroundService (app in background)")
                        VpnLogger.log(TAG, "startForegroundService (app in background)")
                        ctx.startForegroundService(i)
                    }
                } else {
                    ctx.startService(i)
                }
            } catch (e: Exception) {
                Log.e(TAG, "service start failed", e)
                VpnLogger.error(TAG, "service start failed", e)
                NotificationErrorLogger.log(ctx, "start/startService", e)
                try { VpnStateBus.emit("error", e.message ?: e.toString()) } catch (_: Throwable) {}
                throw e
            }
        }

        fun stop(ctx: Context) {
            Log.d(TAG, "MyVpnService.stop")
            VpnLogger.log(TAG, "MyVpnService.stop")
            try {
                val i = Intent(ctx, MyVpnService::class.java).apply {
                    action = ACTION_DISCONNECT
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    ctx.startForegroundService(i)
                } else {
                    ctx.startService(i)
                }
            } catch (e: Exception) {
                Log.e(TAG, "stop failed", e)
                VpnLogger.error(TAG, "stop failed", e)
                NotificationErrorLogger.log(ctx, "stop/startService", e)
            }
        }

        fun kick(): Boolean {
            val now = SystemClock.elapsedRealtime()

            synchronized(kickLock) {
                if (lastKickAtMs != 0L) {
                    val sinceLast = now - lastKickAtMs
                    if (sinceLast in 1 until KICK_MIN_INTERVAL_MS) {
                        Log.w(TAG, "kick too soon (${sinceLast}ms < ${KICK_MIN_INTERVAL_MS}ms) — ignored")
                        try {
                            VpnLogger.log(
                                TAG,
                                "kick ignored (too soon: ${sinceLast}ms < ${KICK_MIN_INTERVAL_MS}ms)"
                            )
                        } catch (_: Throwable) {}
                        return false
                    }
                }
                lastKickAtMs = now
                lastKickCaller = Log.getStackTraceString(Throwable())
            }

            Log.d(TAG, "MyVpnService.kick — caller stack:\n$lastKickCaller")
            try {
                VpnLogger.log(TAG, "MyVpnService.kick — caller:\n$lastKickCaller")
            } catch (_: Throwable) {}

            val svc = instance
            if (svc != null) {
                // ✅ تحقق من isDestroying قبل launch
                if (svc.isDestroying) {
                    VpnLogger.log(TAG, "kick: service destroying — skip reconnect")
                    return false
                }
                kickCounter.incrementAndGet()
                svc.scope.launch {
                    try {
                        svc.reconnect()
                    } catch (e: Throwable) {
                        Log.e(TAG, "kick reconnect failed", e)
                        VpnLogger.error(TAG, "kick reconnect failed", e)
                        NotificationErrorLogger.log(svc, "kick/reconnect", e)
                        try { VpnStateBus.emit("error", e.message ?: e.toString()) } catch (_: Throwable) {}
                    }
                }
                return true
            }

            Log.w(TAG, "kick called but service not running — attempting restart")
            VpnLogger.log(TAG, "kick called but service not running — attempting restart")

            // ✅ استخدام AlarmManager بدلاً من startForegroundService المباشر
            val ctx = appContext
            if (ctx != null) {
                return try {
                    ServiceRestartReceiver.scheduleAlarm(ctx, 1_000L)
                    VpnLogger.log(TAG, "kick: alarm(1s) scheduled for restart")
                    kickCounter.incrementAndGet()
                    true
                } catch (e: Throwable) {
                    Log.e(TAG, "kick restart via AlarmManager failed", e)
                    VpnLogger.error(TAG, "kick restart via AlarmManager failed", e)
                    NotificationErrorLogger.log(ctx, "kick/scheduleAlarm", e)
                    false
                }
            }
            return false
        }
    }

    private var tunnel: WgTunnel? = null
    private var backend: GoBackend? = null
    private var lastArgs: Map<String, Any>? = null
    private var currentConfigName: String? = null
    private var lastNotifText: String? = null

    private var wakeLock: PowerManager.WakeLock? = null
    private var safetyNetJob: Job? = null

    // ✅ AtomicBoolean بدلاً من @Volatile
    private val isConnecting = AtomicBoolean(false)

    @Volatile private var isDestroying = false
    @Volatile private var isManualStop = false
    @Volatile private var isRevoked = false
    @Volatile private var autoReconnectAttempts = 0

    internal val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())

    override fun onCreate() {
        super.onCreate()
        Log.d(TAG, "onCreate")
        VpnLogger.log(TAG, "onCreate")

        instance = this
        isRunning = true
        appContext = applicationContext

        acquireWakeLock()
        scheduleSafetyNetJob()
        startWakeLockRefreshJob()
        scheduleHeartbeat()

        try {
            createChannel()
            startForegroundSafe(buildNotification("الخدمة تعمل"))
            try { VpnStateBus.emit("connecting", null, null) } catch (_: Throwable) {}

            try {
                ServiceRestartReceiver.cancelAlarm(this)
                Log.d(TAG, "onCreate: cancelled pending restart alarm")
                VpnLogger.log(TAG, "onCreate: cancelled pending restart alarm")
            } catch (e: Throwable) {
                Log.w(TAG, "onCreate cancelAlarm failed", e)
                VpnLogger.error(TAG, "onCreate cancelAlarm failed", e)
            }
        } catch (e: Throwable) {
            NotificationErrorLogger.log(this, "onCreate/startForeground", e)
            try { VpnStateBus.emit("error", "فشل بدء الإشعار: ${e.message}") } catch (_: Throwable) {}
        }
    }

    private fun scheduleHeartbeat() {
        try {
            val am = getSystemService(ALARM_SERVICE) as AlarmManager
            val intent = Intent(this, ServiceRestartReceiver::class.java).apply {
                action = ServiceRestartReceiver.ACTION
            }
            val pi = PendingIntent.getBroadcast(
                this, HEARTBEAT_REQ_CODE, intent,
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
            val triggerAt = System.currentTimeMillis() + HEARTBEAT_INTERVAL_MS
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                if (am.canScheduleExactAlarms()) {
                    am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, pi)
                } else {
                    am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, pi)
                }
            } else {
                am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, pi)
            }
            Log.d(TAG, "scheduleHeartbeat: next in ${HEARTBEAT_INTERVAL_MS}ms")
            VpnLogger.log(TAG, "scheduleHeartbeat: next in ${HEARTBEAT_INTERVAL_MS}ms")
        } catch (e: Throwable) {
            Log.w(TAG, "scheduleHeartbeat failed", e)
            VpnLogger.error(TAG, "scheduleHeartbeat failed", e)
        }
    }

    private fun acquireWakeLock() {
        try {
            if (wakeLock?.isHeld == true) return
            val pm = getSystemService(POWER_SERVICE) as PowerManager
            wakeLock = pm.newWakeLock(
                PowerManager.PARTIAL_WAKE_LOCK,
                "MyVpnService::VpnWakeLock"
            )
            wakeLock?.acquire(WAKELOCK_TIMEOUT_MS)
            Log.d(TAG, "acquireWakeLock: acquired for ${WAKELOCK_TIMEOUT_MS}ms")
            VpnLogger.log(TAG, "acquireWakeLock: acquired")
        } catch (e: Throwable) {
            Log.w(TAG, "acquireWakeLock failed", e)
            VpnLogger.error(TAG, "acquireWakeLock failed", e)
        }
    }

    private fun releaseWakeLock() {
        try {
            if (wakeLock?.isHeld == true) {
                wakeLock?.release()
                Log.d(TAG, "releaseWakeLock: released")
            }
            wakeLock = null
        } catch (e: Throwable) {
            Log.w(TAG, "releaseWakeLock failed", e)
        }
    }

    private fun scheduleSafetyNetJob() {
        try {
            ServiceRestartReceiver.scheduleJob(this, SAFETY_NET_INTERVAL_MS)
            Log.d(TAG, "scheduleSafetyNetJob: scheduled in ${SAFETY_NET_INTERVAL_MS}ms")
            VpnLogger.log(TAG, "scheduleSafetyNetJob: scheduled")
        } catch (e: Throwable) {
            Log.w(TAG, "scheduleSafetyNetJob failed", e)
            VpnLogger.error(TAG, "scheduleSafetyNetJob failed", e)
        }
    }

    private fun startWakeLockRefreshJob() {
        safetyNetJob?.cancel()
        safetyNetJob = scope.launch {
            while (isActive) {
                delay(9 * 60 * 1000L)
                if (isRunning && !isDestroying) {
                    Log.d(TAG, "wakeLock refresh tick")
                    acquireWakeLock()
                    scheduleSafetyNetJob()
                    scheduleHeartbeat()
                }
            }
        }
    }

    // ✅ تحقق من وجود واجهة VPN في النظام
    private fun countVpnNetworks(): Int {
        return try {
            val cm = getSystemService(CONNECTIVITY_SERVICE) as ConnectivityManager
            cm.allNetworks.count { n ->
                cm.getNetworkCapabilities(n)?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true
            }
        } catch (e: Throwable) {
            Log.w(TAG, "countVpnNetworks failed", e)
            -1
        }
    }

    // ✅ انتظار ظهور واجهة VPN بعد setState(UP)
    private fun waitForVpnInterface(): Int {
        val deadline = SystemClock.elapsedRealtime() + ESTABLISH_WAIT_MS
        var count = 0
        while (SystemClock.elapsedRealtime() < deadline) {
            count = countVpnNetworks()
            if (count > 0) return count
            try {
                Thread.sleep(ESTABLISH_POLL_INTERVAL_MS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                break
            }
        }
        return count
    }

    // ✅ فحص الاتصال عبر النفق فعلياً
    private fun probeThroughTunnel(): Boolean {
        return try {
            val cm = getSystemService(CONNECTIVITY_SERVICE) as ConnectivityManager
            val vpnNet = cm.allNetworks.firstOrNull { n ->
                cm.getNetworkCapabilities(n)?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true
            }

            if (vpnNet == null) {
                VpnLogger.log(TAG, "probeThroughTunnel: no VPN network found")
                return false
            }

            // جرّب عدة خوادم DNS عبر النفق
            val targets = listOf(
                "1.1.1.1" to 53,
                "8.8.8.8" to 53,
                "9.9.9.9" to 53
            )

            for ((host, port) in targets) {
                try {
                    vpnNet.socketFactory.createSocket().use { sock ->
                        sock.soTimeout = TUNNEL_PROBE_TIMEOUT_MS
                        sock.connect(java.net.InetSocketAddress(host, port), TUNNEL_PROBE_TIMEOUT_MS)
                        VpnLogger.log(TAG, "probeThroughTunnel: $host:$port OK via VPN")
                        return true
                    }
                } catch (e: Throwable) {
                    VpnLogger.log(TAG, "probeThroughTunnel: $host:$port failed: ${e.message}")
                }
            }

            VpnLogger.log(TAG, "probeThroughTunnel: all targets failed")
            false
        } catch (e: Throwable) {
            VpnLogger.error(TAG, "probeThroughTunnel failed", e)
            false
        }
    }

    // ✅ MTU ديناميكي حسب نوع الشبكة
    private fun resolveMtu(args: Map<String, Any>): Int {
        val explicit = when (val v = args["mtu"]) {
            is Int -> v
            is Long -> v.toInt()
            is Double -> v.toInt()
            is String -> v.toIntOrNull()
            else -> null
        }
        if (explicit != null) return explicit.coerceIn(576, 1420)

        return try {
            val cm = getSystemService(CONNECTIVITY_SERVICE) as ConnectivityManager
            val active = cm.activeNetwork
            val caps = cm.getNetworkCapabilities(active)
            when {
                caps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true -> 1420
                caps?.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) == true -> 1280
                caps?.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) == true -> 1420
                else -> 1280
            }
        } catch (_: Throwable) {
            1280
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        Log.d(TAG, "onStartCommand action=${intent?.action}")
        VpnLogger.log(TAG, "onStartCommand action=${intent?.action} startId=$startId")
        scheduleHeartbeat()

        if (intent == null) {
            Log.w(TAG, "Restarted by system (START_STICKY/Always-On) — attempting auto-reconnect")
            VpnLogger.log(TAG, "Restarted by system (START_STICKY/Always-On)")
            NotificationErrorLogger.log(
                this, "onStartCommand/systemRestart", null,
                "intent=null → START_STICKY or Always-On restart"
            )

            if (autoReconnectAttempts >= MAX_AUTO_RECONNECT) {
                Log.w(TAG, "autoReconnect: max attempts reached — stopping sticky loop")
                VpnLogger.log(TAG, "autoReconnect: max attempts reached — stopping")
                isRunning = false
                stopSelf()
                return START_NOT_STICKY
            }
            autoReconnectAttempts++

            try {
                startForegroundSafe(buildNotification("جارٍ إعادة الاتصال..."))
            } catch (_: Throwable) {}

            attemptAutoReconnect()
            return START_STICKY
        }

        autoReconnectAttempts = 0

        return when (intent.action) {
            ACTION_CONNECT -> { handleConnectIntent(intent); START_STICKY }
            ACTION_DISCONNECT -> { handleDisconnectIntent(); START_NOT_STICKY }
            ACTION_KICK -> {
                scope.launch { kick() }
                START_STICKY
            }
            "android.net.VpnService" -> {
                Log.i(TAG, "onStartCommand: Always-on (android.net.VpnService) — auto-reconnect")
                VpnLogger.log(TAG, "onStartCommand: Always-on action — auto-reconnect")
                try {
                    startForegroundSafe(buildNotification("جارٍ إعادة الاتصال..."))
                } catch (_: Throwable) {}
                attemptAutoReconnect()
                START_STICKY
            }
            else -> {
                Log.w(TAG, "unknown action: ${intent.action}")
                VpnLogger.log(TAG, "unknown action: ${intent.action}")
                attemptAutoReconnect()
                START_STICKY
            }
        }
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        Log.w(TAG, "onTaskRemoved — app swiped from recents")
        VpnLogger.log(TAG, "onTaskRemoved — app swiped from recents")
        NotificationErrorLogger.log(this, "onTaskRemoved", null, "app removed from recents")

        try {
            // ✅ 1000ms بدلاً من 0
            ServiceRestartReceiver.scheduleAlarm(this, 1_000L)
            Log.d(TAG, "onTaskRemoved: alarm(1s) scheduled as safety net")
            VpnLogger.log(TAG, "onTaskRemoved: alarm(1s) scheduled")
        } catch (e: Throwable) {
            Log.w(TAG, "onTaskRemoved scheduleAlarm failed", e)
            VpnLogger.error(TAG, "onTaskRemoved scheduleAlarm failed", e)
        }

        try {
            ServiceRestartReceiver.scheduleJob(this, 5_000L)
            Log.d(TAG, "onTaskRemoved: JobScheduler safety net scheduled")
            VpnLogger.log(TAG, "onTaskRemoved: JobScheduler safety net scheduled")
        } catch (e: Throwable) {
            VpnLogger.error(TAG, "onTaskRemoved scheduleJob failed", e)
        }

        scheduleHeartbeat()

        super.onTaskRemoved(rootIntent)
    }

    override fun onRevoke() {
        Log.w(TAG, "onRevoke — VPN permission revoked by system")
        VpnLogger.log(TAG, "onRevoke — VPN permission revoked")
        NotificationErrorLogger.log(this, "onRevoke", null, "permission revoked")

        isRevoked = true
        isManualStop = true

        try { VpnStateBus.emit("error", "تم سحب صلاحية VPN") } catch (_: Throwable) {}

        VpnLogger.state("UNKNOWN", "REVOKED", "onRevoke")

        try {
            tunnel?.let { t -> backend?.setState(t, Tunnel.State.DOWN, null) }
        } catch (_: Throwable) {}
        tunnel = null
        lastArgs = null
        currentConfigName = null
        currentTunnelState = Tunnel.State.DOWN
        tunnelUpTimeMs = 0L
        releaseWakeLock()
        stopForegroundCompat(removeNotification = true)

        try {
            val app = application as? MyVpnApp
            if (app?.isAutoStartEnabled() == true) {
                ServiceRestartReceiver.scheduleAlarm(this, 60_000L)
                Log.d(TAG, "onRevoke: scheduled restart in 60s")
                VpnLogger.log(TAG, "onRevoke: scheduled restart in 60s")
            }
        } catch (e: Throwable) {
            Log.w(TAG, "onRevoke scheduleAlarm failed", e)
            VpnLogger.error(TAG, "onRevoke scheduleAlarm failed", e)
        }

        stopSelf()
        super.onRevoke()
    }

    override fun onDestroy() {
        Log.d(TAG, "onDestroy")
        VpnLogger.log(TAG, "onDestroy")
        isDestroying = true

        VpnLogger.log(
            TAG,
            "onDestroy: ENTER — lastArgs=${lastArgs != null} " +
                "tunnelState=${currentTunnelState} isManualStop=$isManualStop isRevoked=$isRevoked"
        )

        val wasConnected = lastArgs != null || currentTunnelState == Tunnel.State.UP

        // ✅ إغلاق النفق مع retry
        try {
            tunnel?.let { t ->
                val downOk = runCatching {
                    backend?.setState(t, Tunnel.State.DOWN, null)
                    true
                }.getOrElse { e ->
                    Log.w(TAG, "onDestroy: setState(DOWN) failed — retrying after 200ms", e)
                    VpnLogger.error(TAG, "onDestroy setStateDown failed, retrying", e)
                    try {
                        Thread.sleep(200)
                        runCatching {
                            backend?.setState(t, Tunnel.State.DOWN, null)
                            true
                        }.getOrElse { e2 ->
                            Log.e(TAG, "onDestroy: setState(DOWN) failed twice", e2)
                            VpnLogger.error(TAG, "onDestroy setStateDown failed twice", e2)
                            NotificationErrorLogger.log(this, "onDestroy/setStateDown", e2)
                            false
                        }
                    } catch (_: InterruptedException) {
                        Thread.currentThread().interrupt()
                        false
                    }
                }
                if (!downOk) {
                    VpnLogger.log(TAG, "onDestroy: WARNING — tunnel may still be active in system")
                }
            }
        } catch (e: Throwable) {
            Log.w(TAG, "error bringing tunnel down on destroy", e)
            VpnLogger.error(TAG, "onDestroy setStateDown outer failed", e)
            NotificationErrorLogger.log(this, "onDestroy/setStateDownOuter", e)
        }

        safetyNetJob?.cancel()
        safetyNetJob = null
        releaseWakeLock()
        scope.cancel()

        // ✅ إغلاق backend بشكل نظيف
        try { backend = null } catch (_: Throwable) {}
        tunnel = null
        instance = null
        isRunning = false
        appContext = null
        currentTunnelState = Tunnel.State.DOWN
        tunnelUpTimeMs = 0L
        try { VpnStateBus.reset() } catch (_: Throwable) {}

        val app = application as? MyVpnApp
        val hasSavedConfig = try {
            ConfigPersistence.loadLastConfig(this) != null ||
                ConfigPersistence.loadSelectedConfig(this) != null
        } catch (_: Throwable) { false }

        val willRestart = hasSavedConfig && (wasConnected || app?.isAutoStartEnabled() == true)

        VpnLogger.log(
            TAG,
            "onDestroy: willRestart=$willRestart hasSavedConfig=$hasSavedConfig " +
                "wasConnected=$wasConnected autoStart=${app?.isAutoStartEnabled()} " +
                "isManualStop=$isManualStop isRevoked=$isRevoked"
        )

        when {
            isManualStop || isRevoked -> {
                Log.d(TAG, "onDestroy: manual stop or revoked — removing notification, no schedule")
                VpnLogger.log(TAG, "onDestroy: manual stop or revoked")
                stopForegroundCompat(removeNotification = true)
            }
            willRestart -> {
                Log.d(TAG, "onDestroy: will restart — keeping notification DETACHED")
                VpnLogger.log(TAG, "onDestroy: will restart — keeping notification DETACHED")

                try {
                    ServiceRestartReceiver.scheduleAlarm(this, 1_000L)
                    ServiceRestartReceiver.scheduleJob(this, 30_000L)
                    scheduleHeartbeat()
                    VpnLogger.log(TAG, "onDestroy: alarm(1s) + job(30s) + heartbeat scheduled")
                } catch (e: Throwable) {
                    Log.w(TAG, "onDestroy scheduleAlarm/Job failed", e)
                    VpnLogger.error(TAG, "onDestroy scheduleAlarm/Job failed", e)
                }
            }
            else -> {
                Log.d(TAG, "onDestroy: no restart — removing notification")
                VpnLogger.log(TAG, "onDestroy: no restart — removing notification")
                stopForegroundCompat(removeNotification = true)
            }
        }

        super.onDestroy()
    }

    override fun onLowMemory() {
        Log.w(TAG, "onLowMemory — system is very low on memory")
        VpnLogger.log(TAG, "onLowMemory")
        NotificationErrorLogger.log(this, "onLowMemory", null, "system very low")

        acquireWakeLock()
        scheduleSafetyNetJob()
        scheduleHeartbeat()

        try {
            startForegroundSafe(
                buildNotification(
                    if (currentTunnelState == Tunnel.State.UP) "متصل" else "الخدمة تعمل"
                )
            )
        } catch (_: Throwable) {}

        super.onLowMemory()
    }

    override fun onTrimMemory(level: Int) {
        Log.w(TAG, "onTrimMemory level=$level")
        VpnLogger.log(TAG, "onTrimMemory level=$level")

        when {
            level >= TRIM_MEMORY_RUNNING_CRITICAL -> {
                VpnLogger.log(TAG, "onTrimMemory CRITICAL level=$level — freeing memory")
                NotificationErrorLogger.log(this, "onTrimMemory", null, "critical level=$level")

                if (currentTunnelState != Tunnel.State.UP) {
                    try {
                        tunnel = null
                        Log.d(TAG, "onTrimMemory: cleared tunnel (backend kept)")
                    } catch (_: Throwable) {}
                }

                acquireWakeLock()
                scheduleSafetyNetJob()
                scheduleHeartbeat()

                try {
                    startForegroundSafe(
                        buildNotification(
                            if (currentTunnelState == Tunnel.State.UP) "متصل"
                            else "الخدمة تعمل"
                        )
                    )
                } catch (_: Throwable) {}
            }
            level >= TRIM_MEMORY_RUNNING_LOW -> {
                VpnLogger.log(TAG, "onTrimMemory LOW level=$level")
                acquireWakeLock()
            }
            level >= TRIM_MEMORY_UI_HIDDEN -> {
                Log.d(TAG, "onTrimMemory UI_HIDDEN level=$level")
            }
        }

        super.onTrimMemory(level)
    }

    private fun attemptAutoReconnect() {
        if (isDestroying) {
            VpnLogger.log(TAG, "attemptAutoReconnect: service is destroying — skip")
            return
        }

        val inMemory = lastArgs
        if (inMemory != null) {
            Log.i(TAG, "autoReconnect: using in-memory lastArgs")
            VpnLogger.log(TAG, "autoReconnect: using in-memory lastArgs")
            connect(inMemory)
            return
        }

        val savedConfig = try {
            ConfigPersistence.loadLastConfig(this)
                ?: ConfigPersistence.loadSelectedConfig(this)
        } catch (e: Throwable) {
            VpnLogger.error(TAG, "autoReconnect loadConfig failed", e)
            NotificationErrorLogger.log(this, "autoReconnect/loadConfig", e)
            null
        }

        if (savedConfig == null) {
            Log.w(TAG, "autoReconnect: no saved/selected config")
            VpnLogger.log(TAG, "autoReconnect: no saved/selected config")
            NotificationErrorLogger.log(this, "autoReconnect", null, "no saved/selected config")
            try { VpnStateBus.emit("need_config", "لا يوجد إعداد — افتح التطبيق") } catch (_: Throwable) {}
            stopForegroundCompat(removeNotification = true)
            stopSelf()
            return
        }

        if (prepare(this) != null) {
            Log.w(TAG, "autoReconnect: VPN permission missing")
            VpnLogger.log(TAG, "autoReconnect: VPN permission missing")
            NotificationErrorLogger.log(this, "autoReconnect", null, "VPN permission missing")
            updateNotification("صلاحية VPN مطلوبة — افتح التطبيق")
            return
        }

        Log.i(TAG, "autoReconnect: reconnecting with saved/selected config")
        VpnLogger.log(TAG, "autoReconnect: reconnecting with saved/selected config")
        connect(savedConfig)
    }

    private fun handleConnectIntent(intent: Intent) {
        val args = mutableMapOf<String, Any>()
        intent.extras?.keySet()?.forEach { k ->
            intent.extras?.get(k)?.let { v -> args[k] = v }
        }

        if (args.isEmpty() && currentTunnelState == Tunnel.State.UP) {
            Log.i(TAG, "handleConnectIntent: already UP, no args — skip reconnect")
            VpnLogger.log(TAG, "handleConnectIntent: already UP — skip")
            return
        }

        if (args.isEmpty()) {
            Log.w(TAG, "connect intent with no args — attempting auto-reconnect")
            VpnLogger.log(TAG, "connect intent with no args — auto-reconnect")
            attemptAutoReconnect()
            return
        }
        connect(args)
    }

    private fun handleDisconnectIntent() {
        Log.d(TAG, "handling disconnect")
        VpnLogger.log(TAG, "handling disconnect")
        isManualStop = true
        try { VpnStateBus.emit("disconnecting", null) } catch (_: Throwable) {}
        scope.launch {
            try {
                tunnel?.let { t ->
                    Log.d(TAG, "bringing tunnel DOWN")
                    backend?.setState(t, Tunnel.State.DOWN, null)
                }
            } catch (e: Throwable) {
                Log.e(TAG, "disconnect setState failed", e)
                VpnLogger.error(TAG, "disconnect setStateDown failed", e)
                NotificationErrorLogger.log(this@MyVpnService, "disconnect/setStateDown", e)
                try { VpnStateBus.emit("error", e.message ?: e.toString()) } catch (_: Throwable) {}
            } finally {
                tunnel = null
                lastArgs = null
                currentConfigName = null
                currentTunnelState = Tunnel.State.DOWN
                tunnelUpTimeMs = 0L
                try { VpnStateBus.emit("disconnected", null) } catch (_: Throwable) {}
                try { ConfigPersistence.clearLastConfig(this@MyVpnService) } catch (_: Throwable) {}
                stopForegroundCompat(removeNotification = true)
                stopSelf()
            }
        }
    }

    // ==================================================================
    // connect() — النسخة المعدّلة بالكامل
    // ==================================================================
    private fun connect(args: Map<String, Any>) {
        if (isDestroying) {
            Log.w(TAG, "connect called but service is being destroyed")
            VpnLogger.log(TAG, "connect called but service is being destroyed")
            return
        }

        // ✅ AtomicBoolean
        if (!isConnecting.compareAndSet(false, true)) {
            Log.w(TAG, "connect already in progress — ignored")
            VpnLogger.log(TAG, "connect already in progress — ignored")
            return
        }

        try {
            // --- إغلاق النفق القديم بأمان مع retry ---
            tunnel?.let { old ->
                try {
                    backend?.setState(old, Tunnel.State.DOWN, null)
                    Log.d(TAG, "connect: old tunnel DOWN successfully")
                } catch (e: Throwable) {
                    Log.w(TAG, "connect: old tunnel DOWN failed — retrying after 100ms", e)
                    VpnLogger.error(TAG, "connect: old tunnel DOWN failed", e)
                    try {
                        Thread.sleep(100)
                        backend?.setState(old, Tunnel.State.DOWN, null)
                        Log.d(TAG, "connect: old tunnel DOWN succeeded on retry")
                    } catch (e2: Throwable) {
                        Log.e(TAG, "connect: old tunnel DOWN failed twice — continuing anyway", e2)
                        VpnLogger.error(TAG, "connect: old tunnel DOWN failed twice", e2)
                    }
                }
            }
        } catch (_: Throwable) {}
        tunnel = null

        lastArgs = args
        currentConfigName = args["configName"] as? String ?: "VPN Config"

        scope.launch {
            try {
                VpnLogger.log(TAG, "connect: starting config=$currentConfigName")
                VpnLogger.state("IDLE", "CONNECTING", "config=$currentConfigName")

                try { VpnStateBus.emit("connecting", null, currentConfigName) } catch (_: Throwable) {}
                updateNotification("جارٍ الاتصال بـ $currentConfigName...")

                // --- التحقق من الصلاحية ---
                Log.d(TAG, "checking VPN permission via prepare()")
                if (prepare(this@MyVpnService) != null) {
                    Log.e(TAG, "prepare() returned non-null → permission missing")
                    VpnLogger.error(TAG, "connect: prepare() returned non-null — VPN permission missing", null)
                    VpnLogger.state("CONNECTING", "FAILED", "VPN permission missing")
                    NotificationErrorLogger.log(this@MyVpnService, "connect/prepare", null, "VPN permission missing")
                    try { VpnStateBus.emit("error", "صلاحية VPN مطلوبة") } catch (_: Throwable) {}
                    updateNotification("صلاحية VPN مطلوبة — افتح التطبيق")
                    lastArgs = null
                    currentConfigName = null
                    return@launch
                }

                // --- حفظ الإعدادات ---
                try {
                    ConfigPersistence.saveLastConfig(this@MyVpnService, args)
                    VpnLogger.log(TAG, "connect: saved config to persistence")
                } catch (e: Throwable) {
                    VpnLogger.error(TAG, "connect saveLastConfig failed", e)
                    NotificationErrorLogger.log(this@MyVpnService, "connect/saveLastConfig", e)
                }

                // --- بناء Config ---
                Log.d(TAG, "building wireguard config")
                val cfg = try {
                    buildConfig(args)
                } catch (e: Throwable) {
                    Log.e(TAG, "buildConfig failed", e)
                    VpnLogger.error(TAG, "connect buildConfig failed", e)
                    VpnLogger.state("CONNECTING", "FAILED", "buildConfig: ${e.message}")
                    NotificationErrorLogger.log(this@MyVpnService, "connect/buildConfig", e, "args=${args.keys}")
                    try { VpnStateBus.emit("error", "إعدادات غير صالحة: ${e.message}") } catch (_: Throwable) {}
                    updateNotification("إعدادات غير صالحة")
                    lastArgs = null
                    currentConfigName = null
                    return@launch
                }

                // --- إنشاء Backend ---
                if (backend == null) {
                    Log.d(TAG, "creating GoBackend")
                    VpnLogger.log(TAG, "connect: creating GoBackend")
                    backend = GoBackend(this@MyVpnService)
                }

                val t = WgTunnel(currentConfigName ?: "VPN Config")
                tunnel = t

                // --- رفع النفق ---
                Log.d(TAG, "calling setState(UP)")
                val t0 = System.currentTimeMillis()
                try {
                    backend!!.setState(t, Tunnel.State.UP, cfg)
                    val elapsed = System.currentTimeMillis() - t0
                    Log.i(TAG, "tunnel UP successfully in ${elapsed}ms")
                    VpnLogger.log(TAG, "connect: tunnel UP in ${elapsed}ms")
                    VpnLogger.state("CONNECTING", "UP", "success in ${elapsed}ms")
                    autoReconnectAttempts = 0
                    try { VpnStateBus.emit("connected", null, currentConfigName) } catch (_: Throwable) {}
                    updateNotification("متصل — $currentConfigName")

                    // ✅ التحقق الإلزامي من establish()
                    val vpnIfCount = waitForVpnInterface()
                    VpnLogger.log(TAG, "connect: VPN networks count=$vpnIfCount (after establish wait)")
                    Log.d(TAG, "connect: VPN networks count=$vpnIfCount (after establish wait)")

                    if (vpnIfCount <= 0) {
                        VpnLogger.error(
                            TAG,
                            "connect: establish() FAILED — 0 VPN interfaces after ${ESTABLISH_WAIT_MS}ms",
                            null
                        )
                        NotificationErrorLogger.log(
                            this@MyVpnService, "connect/establishFailed", null,
                            "0 VPN networks after ${ESTABLISH_WAIT_MS}ms — establish() failed"
                        )
                        VpnLogger.state("UP", "FAILED", "establish() failed")

                        try {
                            backend!!.setState(t, Tunnel.State.DOWN, null)
                        } catch (_: Throwable) {}

                        tunnel = null
                        lastArgs = null
                        currentConfigName = null
                        currentTunnelState = Tunnel.State.DOWN
                        tunnelUpTimeMs = 0L

                        try {
                            VpnStateBus.emit("error", "فشل إنشاء واجهة VPN — تحقق من الصلاحيات")
                        } catch (_: Throwable) {}
                        updateNotification("فشل إنشاء واجهة VPN")
                        return@launch
                    }

                    // ✅ فحص الاتصال عبر النفق فعلياً
                    scope.launch {
                        delay(800L)
                        val tunnelOk = probeThroughTunnel()
                        VpnLogger.log(TAG, "connect: tunnel connectivity probe = $tunnelOk")
                        Log.d(TAG, "connect: tunnel connectivity probe = $tunnelOk")

                        if (!tunnelOk) {
                            VpnLogger.error(
                                TAG,
                                "connect: tunnel probe FAILED — traffic not flowing through VPN",
                                null
                            )
                            NotificationErrorLogger.log(
                                this@MyVpnService, "connect/tunnelProbeFailed", null,
                                "traffic not flowing through VPN"
                            )
                            try {
                                VpnStateBus.emit("error", "النفق مفتوح لكن حركة المرور لا تمر — تحقق من الخادم")
                            } catch (_: Throwable) {}
                            updateNotification("النفق مفتوح لكن لا حركة مرور")
                        } else {
                            VpnLogger.log(TAG, "connect: tunnel probe OK — traffic flowing")
                        }
                    }

                    // ✅ مراقبة إضافية بعد 2 ثانية
                    scope.launch {
                        delay(2000L)
                        val after = countVpnNetworks()
                        VpnLogger.log(TAG, "connect: VPN networks count=$after (after 2s)")
                        Log.d(TAG, "connect: VPN networks count=$after (after 2s)")
                        if (after == 0) {
                            VpnLogger.error(
                                TAG,
                                "connect: WARNING — 0 VPN networks after 2s! tunnel may have dropped",
                                null
                            )
                            NotificationErrorLogger.log(
                                this@MyVpnService, "connect/noVpnInterfaceAfter2s", null,
                                "0 VPN networks after 2s"
                            )
                        }
                    }

                } catch (e: Throwable) {
                    val elapsed = System.currentTimeMillis() - t0
                    Log.e(TAG, "WireGuard setState(UP) FAILED after ${elapsed}ms", e)
                    VpnLogger.error(TAG, "connect setState(UP) failed after ${elapsed}ms", e)
                    VpnLogger.state("CONNECTING", "FAILED", "setState(UP): ${e.message}")
                    NotificationErrorLogger.log(this@MyVpnService, "connect/setStateUp", e, "config=$currentConfigName")
                    try { VpnStateBus.emit("error", "فشل النفق: ${e.message}") } catch (_: Throwable) {}
                    updateNotification("فشل الاتصال — اضغط لإعادة المحاولة")
                    tunnel = null
                    lastArgs = null
                    currentConfigName = null
                }
            } catch (e: Throwable) {
                Log.e(TAG, "connect failed", e)
                VpnLogger.error(TAG, "connect outer failed", e)
                VpnLogger.state("CONNECTING", "FAILED", "outer: ${e.message}")
                NotificationErrorLogger.log(this@MyVpnService, "connect/outer", e)
                try { VpnStateBus.emit("error", e.message ?: e.toString()) } catch (_: Throwable) {}
                updateNotification("خطأ: ${e.message}")
                try {
                    tunnel?.let { t -> backend?.setState(t, Tunnel.State.DOWN, null) }
                } catch (_: Throwable) {}
                tunnel = null
                lastArgs = null
                currentConfigName = null
            } finally {
                // ✅ تحرير AtomicBoolean
                isConnecting.set(false)
            }
        }
    }

    internal fun reconnect() {
        val stack = Log.getStackTraceString(Throwable())
        Log.d(TAG, "reconnect() — caller stack:\n$stack")
        try { VpnLogger.log(TAG, "reconnect() — caller:\n$stack") } catch (_: Throwable) {}

        if (isConnecting.get()) {
            Log.w(TAG, "reconnect: connect already in progress — ignored")
            VpnLogger.log(TAG, "reconnect: connect already in progress — ignored")
            return
        }

        val args = lastArgs ?: run {
            Log.w(TAG, "reconnect: no lastArgs — trying saved config")
            VpnLogger.log(TAG, "reconnect: no lastArgs — trying saved config")
            NotificationErrorLogger.log(this, "reconnect", null, "no lastArgs")
            attemptAutoReconnect()
            return
        }

        try {
            tunnel?.let { t -> backend?.setState(t, Tunnel.State.DOWN, null) }
        } catch (e: Throwable) {
            Log.w(TAG, "reconnect: down failed", e)
            VpnLogger.error(TAG, "reconnect setStateDown failed", e)
            NotificationErrorLogger.log(this, "reconnect/setStateDown", e)
        }
        tunnel = null

        connect(args)
    }

    internal fun hasLastArgs(): Boolean = lastArgs != null

    // ==================================================================
    // buildConfig() — النسخة المعدّلة
    // ==================================================================
    private fun buildConfig(args: Map<String, Any>): Config {
        Log.d(TAG, "بناء إعدادات WireGuard...")
        VpnLogger.log(TAG, "buildConfig: building WireGuard config")

        fun req(key: String): String {
            val v = args[key] as? String
            if (v.isNullOrBlank()) throw IllegalArgumentException("missing/empty: $key")
            return v.trim()
        }

        val privateKey = req("privateKey")
        val address = req("address")
        val peerPublicKey = req("peerPublicKey")
        val endpoint = req("endpoint")

        // ✅ التحقق من صيغة endpoint
        require(endpoint.contains(":")) {
            "endpoint must be in host:port format, got: $endpoint"
        }
        val parts = endpoint.split(":", limit = 2)
        val host = parts[0].trim()
        val port = parts.getOrNull(1)?.trim()?.toIntOrNull()
        require(host.isNotEmpty()) { "endpoint host is empty" }
        require(port != null && port in 1..65535) {
            "endpoint port invalid: ${parts.getOrNull(1)}"
        }

        // ✅ DNS متعدد احتياطي
        val dns = (args["dns"] as? String)?.trim().takeUnless { it.isNullOrEmpty() }
            ?: DEFAULT_DNS

        // ✅ الاحتفاظ بـ IPv6 (لا تحذفه بصمت)
        val allowedIpsRaw = req("allowedIps")
        val allowedIpsList = allowedIpsRaw
            .split(',')
            .map { it.trim() }
            .filter { it.isNotEmpty() }

        if (allowedIpsList.isEmpty()) {
            throw IllegalArgumentException("allowedIps is empty after parsing")
        }

        val allowedIps = allowedIpsList.joinToString(", ")

        // ✅ MTU ديناميكي
        val mtu = resolveMtu(args)

        val keepalive: Int = when (val v = args["persistentKeepalive"]) {
            is Int -> v
            is Long -> v.toInt()
            is Double -> v.toInt()
            is String -> v.toIntOrNull()
                ?: throw IllegalArgumentException("invalid keepalive: $v")
            null -> throw IllegalArgumentException("missing: persistentKeepalive")
            else -> throw IllegalArgumentException("unexpected keepalive type: ${v::class}")
        }

        Log.d(TAG, "MTU: $mtu, Keepalive: $keepalive, DNS: $dns")
        VpnLogger.log(TAG, "buildConfig: MTU=$mtu Keepalive=$keepalive dns=$dns endpoint=$endpoint")
        VpnLogger.log(TAG, "buildConfig: address=$address allowedIps=$allowedIps (raw=$allowedIpsRaw)")
        VpnLogger.log(TAG, "buildConfig: endpoint parsed host=$host port=$port")

        val iface = com.wireguard.config.Interface.Builder()
            .parsePrivateKey(privateKey)
            .parseAddresses(address)
            .parseDnsServers(dns)
            .parseMtu(mtu.toString())
            .build()

        val peer = com.wireguard.config.Peer.Builder()
            .parsePublicKey(peerPublicKey)
            .parseEndpoint(endpoint)
            .parseAllowedIPs(allowedIps)
            .parsePersistentKeepalive(keepalive.toString())
            .build()

        return Config.Builder().setInterface(iface).addPeer(peer).build()
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ch = NotificationChannel(
                CHANNEL_ID, "VPN Status", NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "حالة اتصال VPN"
                setShowBadge(false)
                setSound(null, null)
                enableVibration(false)
            }
            (getSystemService(NOTIFICATION_SERVICE) as NotificationManager)
                .createNotificationChannel(ch)
        }
    }

    private fun buildNotification(text: String): Notification {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_NEW_TASK
        }
        val openPending = PendingIntent.getActivity(
            this, 0, openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val stopIntent = Intent(this, MyVpnService::class.java).apply {
            action = ACTION_DISCONNECT
        }
        val stopPending = PendingIntent.getService(
            this, 1, stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val largeIcon = try {
            BitmapFactory.decodeResource(resources, R.drawable.ic_notification_large)
        } catch (_: Throwable) { null }

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("SY VPN")
            .setContentText(text)
            .setSmallIcon(R.drawable.ic_notification)
            .apply {
                if (largeIcon != null) setLargeIcon(largeIcon)
            }
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setOnlyAlertOnce(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setContentIntent(openPending)
            .addAction(0, "إيقاف", stopPending)
            .build()
    }

    private fun startForegroundSafe(n: Notification) {
        try {
            VpnLogger.log(TAG, "startForegroundSafe sdk=${Build.VERSION.SDK_INT}")
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(
                    NOTIF_ID, n,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
                )
            } else {
                startForeground(NOTIF_ID, n)
            }
            VpnLogger.log(TAG, "startForegroundSafe: OK")
        } catch (e: Throwable) {
            VpnLogger.error(TAG, "startForegroundSafe FAILED", e)
            NotificationErrorLogger.log(this, "startForegroundSafe", e, "sdk=${Build.VERSION.SDK_INT}")
            throw e
        }
    }

    private fun updateNotification(text: String) {
        if (text == lastNotifText) return
        lastNotifText = text

        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                val granted = ContextCompat.checkSelfPermission(
                    this, Manifest.permission.POST_NOTIFICATIONS
                ) == PackageManager.PERMISSION_GRANTED
                if (!granted) {
                    Log.w(TAG, "POST_NOTIFICATIONS not granted!")
                    VpnLogger.log(TAG, "updateNotification: POST_NOTIFICATIONS not granted")
                    NotificationErrorLogger.log(
                        this, "updateNotification/permission", null,
                        "POST_NOTIFICATIONS not granted"
                    )
                    try {
                        VpnStateBus.emit("error", "صلاحية الإشعارات ممنوعة! اذهب لإعدادات الهاتف واسمح بها.")
                    } catch (_: Throwable) {}
                    return
                }
            }

            Log.d(TAG, "تحديث الإشعار إلى: $text")
            val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
            nm.notify(NOTIF_ID, buildNotification(text))
        } catch (e: Throwable) {
            Log.e(TAG, "فشل تحديث الإشعار", e)
            VpnLogger.error(TAG, "updateNotification failed: $text", e)
            NotificationErrorLogger.log(this, "updateNotification", e, "text=$text")
            try { VpnStateBus.emit("error", "فشل تحديث الإشعار: ${e.message}") } catch (_: Throwable) {}
        }
    }

    private fun stopForegroundCompat(removeNotification: Boolean = true) {
        try {
            VpnLogger.log(TAG, "stopForegroundCompat removeNotification=$removeNotification")
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                val flag = if (removeNotification) {
                    STOP_FOREGROUND_REMOVE
                } else {
                    STOP_FOREGROUND_DETACH
                }
                stopForeground(flag)
            } else {
                @Suppress("DEPRECATION")
                stopForeground(removeNotification)
            }
        } catch (e: Throwable) {
            VpnLogger.error(TAG, "stopForegroundCompat failed", e)
            NotificationErrorLogger.log(this, "stopForegroundCompat", e)
        }
    }
}

// ------------------------------------------------------------------
// WgTunnel
// ------------------------------------------------------------------
class WgTunnel(
    private val configName: String = "VPN Config"
) : Tunnel {
    @Volatile private var _state: Tunnel.State = Tunnel.State.DOWN

    override fun getName(): String = configName

    override fun onStateChange(newState: Tunnel.State) {
        val prev = _state.name
        _state = newState
        MyVpnService.setTunnelState(newState)

        Log.d("VPN_TAG", "WgTunnel[$configName].onStateChange → $newState")
        VpnLogger.state(prev, newState.name, "WgTunnel[$configName].onStateChange")

        try {
            when (newState) {
                Tunnel.State.UP -> VpnStateBus.emit("connected", null, configName)
                Tunnel.State.DOWN -> VpnStateBus.emit("disconnected", null)
                Tunnel.State.TOGGLE -> { }
            }
        } catch (_: Throwable) {}
    }

    var state: Tunnel.State
        get() = _state
        set(v) { _state = v }
}
