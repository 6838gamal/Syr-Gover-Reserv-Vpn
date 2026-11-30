package gamalsolutions.syria.syrgovervpn

import android.Manifest
import android.app.*
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.net.VpnService
import android.os.Build
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.wireguard.android.backend.GoBackend
import com.wireguard.android.backend.Tunnel
import com.wireguard.config.Config
import kotlinx.coroutines.*

// ==================================================================
// NotificationErrorLogger  (بدون تغيير جوهري — أضفنا VpnLogger.error)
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
        try {
            val f = java.io.File(context.filesDir, FILE_NAME)
            if (f.exists() && f.length() > MAX_SIZE) f.delete()
            f.appendText(msg + "\n")
        } catch (_: Throwable) {}

        // ✅ NEW: سجّل أيضاً في VpnLogger (errors_*.txt)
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
        private const val CHANNEL_ID = "vpn_channel"
        private const val NOTIF_ID = 1001

        private const val ACTION_CONNECT = "connect"
        private const val ACTION_DISCONNECT = "disconnect"
        private const val ACTION_KICK = "kick"

        const val ACTION_START = ACTION_CONNECT
        const val ACTION_STOP  = ACTION_DISCONNECT
        const val ACTION_RESTART = ACTION_KICK

        @Volatile
        var isRunning: Boolean = false
            private set

        @Volatile
        var appContext: Context? = null
            private set

        @Volatile
        var currentTunnelState: Tunnel.State = Tunnel.State.DOWN
            private set

        internal fun setTunnelState(state: Tunnel.State) {
            currentTunnelState = state
        }

        @Volatile
        private var instance: MyVpnService? = null

        fun start(ctx: Context, args: Map<String, Any>) {
            Log.d(TAG, "MyVpnService.start args=${args.keys}")
            VpnLogger.log(TAG, "MyVpnService.start args=${args.keys}")   // ✅ NEW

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
                        VpnLogger.log(TAG, "startService (app in foreground)")   // ✅ NEW
                        ctx.startService(i)
                    } else {
                        Log.d(TAG, "startForegroundService (app in background)")
                        VpnLogger.log(TAG, "startForegroundService (app in background)")   // ✅ NEW
                        ctx.startForegroundService(i)
                    }
                } else {
                    ctx.startService(i)
                }
            } catch (e: Exception) {
                Log.e(TAG, "service start failed", e)
                VpnLogger.error(TAG, "service start failed", e)   // ✅ NEW
                NotificationErrorLogger.log(ctx, "start/startService", e)
                try { VpnStateBus.emit("error", e.message ?: e.toString()) } catch (_: Throwable) {}
                throw e
            }
        }

        fun stop(ctx: Context) {
            Log.d(TAG, "MyVpnService.stop")
            VpnLogger.log(TAG, "MyVpnService.stop")   // ✅ NEW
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
                VpnLogger.error(TAG, "stop failed", e)   // ✅ NEW
                NotificationErrorLogger.log(ctx, "stop/startService", e)
            }
        }

        fun kick() {
            Log.d(TAG, "MyVpnService.kick")
            VpnLogger.log(TAG, "MyVpnService.kick")   // ✅ NEW
            instance?.let { svc ->
                svc.scope.launch {
                    try { svc.reconnect() }
                    catch (e: Throwable) {
                        Log.e(TAG, "kick reconnect failed", e)
                        VpnLogger.error(TAG, "kick reconnect failed", e)   // ✅ NEW
                        NotificationErrorLogger.log(svc, "kick/reconnect", e)
                        try { VpnStateBus.emit("error", e.message ?: e.toString()) } catch (_: Throwable) {}
                    }
                }
            } ?: run {
                Log.w(TAG, "kick called but service not running")
                VpnLogger.log(TAG, "kick called but service not running")   // ✅ NEW
            }
        }
    }

    private var tunnel: WgTunnel? = null
    private var backend: GoBackend? = null
    private var lastArgs: Map<String, Any>? = null
    private var currentConfigName: String? = null
    private var lastNotifText: String? = null

    @Volatile private var isConnecting = false
    @Volatile private var isDestroying = false

    internal val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())

    override fun onCreate() {
        super.onCreate()
        Log.d(TAG, "onCreate")
        VpnLogger.log(TAG, "onCreate")   // ✅ NEW

        instance = this
        isRunning = true
        appContext = applicationContext

        try {
            createChannel()
            startForegroundSafe(buildNotification("الخدمة تعمل"))
            try { VpnStateBus.emit("connecting", null, null) } catch (_: Throwable) {}

            try {
                ServiceRestartReceiver.cancelAlarm(this)
                Log.d(TAG, "onCreate: cancelled pending restart alarm")
                VpnLogger.log(TAG, "onCreate: cancelled pending restart alarm")   // ✅ NEW
            } catch (e: Throwable) {
                Log.w(TAG, "onCreate cancelAlarm failed", e)
                VpnLogger.error(TAG, "onCreate cancelAlarm failed", e)   // ✅ NEW
            }
        } catch (e: Throwable) {
            NotificationErrorLogger.log(this, "onCreate/startForeground", e)
            try { VpnStateBus.emit("error", "فشل بدء الإشعار: ${e.message}") } catch (_: Throwable) {}
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        Log.d(TAG, "onStartCommand action=${intent?.action}")
        VpnLogger.log(TAG, "onStartCommand action=${intent?.action} startId=$startId")   // ✅ NEW

        if (intent == null) {
            Log.w(TAG, "Restarted by system (START_STICKY/Always-On) — attempting auto-reconnect")
            VpnLogger.log(TAG, "Restarted by system (START_STICKY/Always-On)")   // ✅ NEW
            NotificationErrorLogger.log(
                this, "onStartCommand/systemRestart", null,
                "intent=null → START_STICKY or Always-On restart"
            )
            try {
                startForegroundSafe(buildNotification("جارٍ إعادة الاتصال..."))
            } catch (_: Throwable) {}

            attemptAutoReconnect()
            return START_STICKY
        }

        return when (intent.action) {
            ACTION_CONNECT -> { handleConnectIntent(intent); START_STICKY }
            ACTION_DISCONNECT -> { handleDisconnectIntent(); START_NOT_STICKY }
            ACTION_KICK -> { kick(); START_STICKY }
            else -> {
                Log.w(TAG, "unknown action: ${intent.action}")
                VpnLogger.log(TAG, "unknown action: ${intent.action}")   // ✅ NEW
                START_NOT_STICKY
            }
        }
    }

    // ==================================================================
    // onTaskRemoved — إعادة تشغيل فورية + شبكتا أمان
    // ==================================================================
    override fun onTaskRemoved(rootIntent: Intent?) {
        Log.w(TAG, "onTaskRemoved — app swiped from recents")
        VpnLogger.log(TAG, "onTaskRemoved — app swiped from recents")   // ✅ NEW
        NotificationErrorLogger.log(this, "onTaskRemoved", null, "app removed from recents")

        // 1) إعادة تشغيل فورية
        try {
            val restartIntent = Intent(applicationContext, MyVpnService::class.java).apply {
                action = ACTION_CONNECT
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                startForegroundService(restartIntent)
            } else {
                startService(restartIntent)
            }
            Log.d(TAG, "onTaskRemoved: immediate restart triggered")
            VpnLogger.log(TAG, "onTaskRemoved: immediate restart triggered")   // ✅ NEW
        } catch (e: Throwable) {
            Log.w(TAG, "onTaskRemoved immediate restart failed", e)
            VpnLogger.error(TAG, "onTaskRemoved immediate restart failed", e)   // ✅ NEW
            NotificationErrorLogger.log(this, "onTaskRemoved/restart", e)
        }

        // 2) شبكة أمان: Alarm فوري
        try {
            ServiceRestartReceiver.scheduleAlarm(this, 0)
            Log.d(TAG, "onTaskRemoved: alarm(0) scheduled as safety net")
            VpnLogger.log(TAG, "onTaskRemoved: alarm(0) scheduled")   // ✅ NEW
        } catch (e: Throwable) {
            Log.w(TAG, "onTaskRemoved scheduleAlarm failed", e)
            VpnLogger.error(TAG, "onTaskRemoved scheduleAlarm failed", e)   // ✅ NEW
        }

        // 3) شبكة أمان ثانية: JobScheduler
        try {
            ServiceRestartReceiver.scheduleJob(this, 5_000L)
            Log.d(TAG, "onTaskRemoved: JobScheduler safety net scheduled")
            VpnLogger.log(TAG, "onTaskRemoved: JobScheduler safety net scheduled")   // ✅ NEW
        } catch (e: Throwable) {
            VpnLogger.error(TAG, "onTaskRemoved scheduleJob failed", e)   // ✅ NEW
        }

        super.onTaskRemoved(rootIntent)
    }

    override fun onRevoke() {
        Log.w(TAG, "onRevoke — VPN permission revoked by system")
        VpnLogger.log(TAG, "onRevoke — VPN permission revoked")   // ✅ NEW
        NotificationErrorLogger.log(this, "onRevoke", null, "permission revoked")
        try { VpnStateBus.emit("error", "تم سحب صلاحية VPN") } catch (_: Throwable) {}

        VpnLogger.state("UNKNOWN", "REVOKED", "onRevoke")   // ✅ NEW

        try {
            tunnel?.let { t -> backend?.setState(t, Tunnel.State.DOWN, null) }
        } catch (_: Throwable) {}
        tunnel = null
        lastArgs = null
        currentConfigName = null
        stopForegroundCompat(removeNotification = true)

        try {
            val app = application as? MyVpnApp
            if (app?.isAutoStartEnabled() == true) {
                ServiceRestartReceiver.scheduleAlarm(this, 60)
                Log.d(TAG, "onRevoke: scheduled restart in 60min")
                VpnLogger.log(TAG, "onRevoke: scheduled restart in 60min")   // ✅ NEW
            }
        } catch (e: Throwable) {
            Log.w(TAG, "onRevoke scheduleAlarm failed", e)
            VpnLogger.error(TAG, "onRevoke scheduleAlarm failed", e)   // ✅ NEW
        }

        stopSelf()
        super.onRevoke()
    }

    override fun onDestroy() {
        Log.d(TAG, "onDestroy")
        VpnLogger.log(TAG, "onDestroy")   // ✅ NEW
        isDestroying = true

        try {
            tunnel?.let { t -> backend?.setState(t, Tunnel.State.DOWN, null) }
        } catch (e: Throwable) {
            Log.w(TAG, "error bringing tunnel down on destroy", e)
            VpnLogger.error(TAG, "onDestroy setStateDown failed", e)   // ✅ NEW
            NotificationErrorLogger.log(this, "onDestroy/setStateDown", e)
        }

        scope.cancel()
        backend = null
        tunnel = null
        instance = null
        isRunning = false
        appContext = null
        currentTunnelState = Tunnel.State.DOWN
        try { VpnStateBus.reset() } catch (_: Throwable) {}

        val app = application as? MyVpnApp
        val hasSavedConfig = try {
            ConfigPersistence.loadLastConfig(this) != null
        } catch (_: Throwable) { false }
        val willRestart = app?.isAutoStartEnabled() == true && hasSavedConfig

        VpnLogger.log(TAG, "onDestroy: willRestart=$willRestart hasSavedConfig=$hasSavedConfig")   // ✅ NEW

        if (willRestart) {
            Log.d(TAG, "onDestroy: will restart — keeping notification DETACHED")
            VpnLogger.log(TAG, "onDestroy: keeping notification DETACHED")   // ✅ NEW
            stopForegroundCompat(removeNotification = false)
            try {
                ServiceRestartReceiver.scheduleAlarm(this, 0)
                ServiceRestartReceiver.scheduleJob(this, 30_000L)
                VpnLogger.log(TAG, "onDestroy: alarm(0) + job(30s) scheduled")   // ✅ NEW
            } catch (e: Throwable) {
                Log.w(TAG, "onDestroy scheduleAlarm/Job failed", e)
                VpnLogger.error(TAG, "onDestroy scheduleAlarm/Job failed", e)   // ✅ NEW
            }
        } else {
            Log.d(TAG, "onDestroy: manual stop — removing notification")
            VpnLogger.log(TAG, "onDestroy: manual stop — removing notification")   // ✅ NEW
            stopForegroundCompat(removeNotification = true)
        }

        super.onDestroy()
    }

    override fun onLowMemory() {
        Log.w(TAG, "onLowMemory — system is low on memory")
        VpnLogger.log(TAG, "onLowMemory")   // ✅ NEW
        NotificationErrorLogger.log(this, "onLowMemory", null, "system low memory")
        super.onLowMemory()
    }

    override fun onTrimMemory(level: Int) {
        Log.w(TAG, "onTrimMemory level=$level")
        if (level >= TRIM_MEMORY_RUNNING_CRITICAL) {
            VpnLogger.log(TAG, "onTrimMemory CRITICAL level=$level")   // ✅ NEW
            NotificationErrorLogger.log(this, "onTrimMemory", null, "critical level=$level")
        }
        super.onTrimMemory(level)
    }

    private fun attemptAutoReconnect() {
        if (isDestroying) {
            VpnLogger.log(TAG, "attemptAutoReconnect: service is destroying — skip")   // ✅ NEW
            return
        }

        val savedConfig = try {
            ConfigPersistence.loadLastConfig(this)
        } catch (e: Throwable) {
            VpnLogger.error(TAG, "autoReconnect loadConfig failed", e)   // ✅ NEW
            NotificationErrorLogger.log(this, "autoReconnect/loadConfig", e)
            null
        }

        if (savedConfig == null) {
            Log.w(TAG, "autoReconnect: no saved config — keeping service alive")
            VpnLogger.log(TAG, "autoReconnect: no saved config")   // ✅ NEW
            NotificationErrorLogger.log(this, "autoReconnect", null, "no saved config")
            updateNotification("غير متصل — لا توجد إعدادات محفوظة")
            return
        }

        if (prepare(this) != null) {
            Log.w(TAG, "autoReconnect: VPN permission missing")
            VpnLogger.log(TAG, "autoReconnect: VPN permission missing")   // ✅ NEW
            NotificationErrorLogger.log(this, "autoReconnect", null, "VPN permission missing")
            updateNotification("صلاحية VPN مطلوبة — افتح التطبيق")
            return
        }

        Log.i(TAG, "autoReconnect: reconnecting with saved config")
        VpnLogger.log(TAG, "autoReconnect: reconnecting with saved config")   // ✅ NEW
        connect(savedConfig)
    }

    private fun handleConnectIntent(intent: Intent) {
        val args = mutableMapOf<String, Any>()
        intent.extras?.keySet()?.forEach { k ->
            intent.extras?.get(k)?.let { v -> args[k] = v }
        }
        if (args.isEmpty()) {
            Log.w(TAG, "connect intent with no args — attempting auto-reconnect")
            VpnLogger.log(TAG, "connect intent with no args — auto-reconnect")   // ✅ NEW
            attemptAutoReconnect()
            return
        }
        connect(args)
    }

    private fun handleDisconnectIntent() {
        Log.d(TAG, "handling disconnect")
        VpnLogger.log(TAG, "handling disconnect")   // ✅ NEW
        try { VpnStateBus.emit("disconnecting", null) } catch (_: Throwable) {}
        scope.launch {
            try {
                tunnel?.let { t ->
                    Log.d(TAG, "bringing tunnel DOWN")
                    backend?.setState(t, Tunnel.State.DOWN, null)
                }
            } catch (e: Throwable) {
                Log.e(TAG, "disconnect setState failed", e)
                VpnLogger.error(TAG, "disconnect setStateDown failed", e)   // ✅ NEW
                NotificationErrorLogger.log(this@MyVpnService, "disconnect/setStateDown", e)
                try { VpnStateBus.emit("error", e.message ?: e.toString()) } catch (_: Throwable) {}
            } finally {
                tunnel = null
                lastArgs = null
                currentConfigName = null
                try { VpnStateBus.emit("disconnected", null) } catch (_: Throwable) {}
                try { ConfigPersistence.clearLastConfig(this@MyVpnService) } catch (_: Throwable) {}
                stopForegroundCompat(removeNotification = true)
                stopSelf()
            }
        }
    }

    private fun connect(args: Map<String, Any>) {
        if (isDestroying) {
            Log.w(TAG, "connect called but service is being destroyed")
            VpnLogger.log(TAG, "connect called but service is being destroyed")   // ✅ NEW
            return
        }
        if (isConnecting) {
            Log.w(TAG, "connect already in progress — ignored")
            VpnLogger.log(TAG, "connect already in progress — ignored")   // ✅ NEW
            return
        }
        isConnecting = true

        try {
            tunnel?.let { old -> backend?.setState(old, Tunnel.State.DOWN, null) }
        } catch (_: Throwable) {}
        tunnel = null

        lastArgs = args
        currentConfigName = args["configName"] as? String ?: "VPN Config"

        scope.launch {
            try {
                VpnLogger.log(TAG, "connect: starting config=$currentConfigName")   // ✅ NEW
                VpnLogger.state("IDLE", "CONNECTING", "config=$currentConfigName")   // ✅ NEW

                try { VpnStateBus.emit("connecting", null, currentConfigName) } catch (_: Throwable) {}
                updateNotification("جارٍ الاتصال بـ $currentConfigName...")

                Log.d(TAG, "checking VPN permission via prepare()")
                if (prepare(this@MyVpnService) != null) {
                    Log.e(TAG, "prepare() returned non-null → permission missing")
                    VpnLogger.error(TAG, "connect: prepare() returned non-null — VPN permission missing", null)   // ✅ NEW
                    VpnLogger.state("CONNECTING", "FAILED", "VPN permission missing")   // ✅ NEW
                    NotificationErrorLogger.log(this@MyVpnService, "connect/prepare", null, "VPN permission missing")
                    try { VpnStateBus.emit("error", "صلاحية VPN مطلوبة") } catch (_: Throwable) {}
                    updateNotification("صلاحية VPN مطلوبة — افتح التطبيق")
                    lastArgs = null
                    currentConfigName = null
                    return@launch
                }

                try {
                    ConfigPersistence.saveLastConfig(this@MyVpnService, args)
                    VpnLogger.log(TAG, "connect: saved config to persistence")   // ✅ NEW
                } catch (e: Throwable) {
                    VpnLogger.error(TAG, "connect saveLastConfig failed", e)   // ✅ NEW
                    NotificationErrorLogger.log(this@MyVpnService, "connect/saveLastConfig", e)
                }

                Log.d(TAG, "building wireguard config")
                val cfg = try {
                    buildConfig(args)
                } catch (e: Throwable) {
                    Log.e(TAG, "buildConfig failed", e)
                    VpnLogger.error(TAG, "connect buildConfig failed", e)   // ✅ NEW
                    VpnLogger.state("CONNECTING", "FAILED", "buildConfig: ${e.message}")   // ✅ NEW
                    NotificationErrorLogger.log(this@MyVpnService, "connect/buildConfig", e, "args=${args.keys}")
                    try { VpnStateBus.emit("error", "إعدادات غير صالحة: ${e.message}") } catch (_: Throwable) {}
                    updateNotification("إعدادات غير صالحة")
                    lastArgs = null
                    currentConfigName = null
                    return@launch
                }

                if (backend == null) {
                    Log.d(TAG, "creating GoBackend")
                    VpnLogger.log(TAG, "connect: creating GoBackend")   // ✅ NEW
                    backend = GoBackend(this@MyVpnService)
                }

                val t = WgTunnel(currentConfigName ?: "VPN Config")
                tunnel = t

                Log.d(TAG, "calling setState(UP)")
                val t0 = System.currentTimeMillis()
                try {
                    backend!!.setState(t, Tunnel.State.UP, cfg)
                    val elapsed = System.currentTimeMillis() - t0
                    Log.i(TAG, "tunnel UP successfully in ${elapsed}ms")
                    VpnLogger.log(TAG, "connect: tunnel UP in ${elapsed}ms")   // ✅ NEW
                    VpnLogger.state("CONNECTING", "UP", "success in ${elapsed}ms")   // ✅ NEW
                    try { VpnStateBus.emit("connected", null, currentConfigName) } catch (_: Throwable) {}
                    updateNotification("متصل — $currentConfigName")
                } catch (e: Throwable) {
                    val elapsed = System.currentTimeMillis() - t0
                    Log.e(TAG, "WireGuard setState(UP) FAILED after ${elapsed}ms", e)
                    VpnLogger.error(TAG, "connect setState(UP) failed after ${elapsed}ms", e)   // ✅ NEW
                    VpnLogger.state("CONNECTING", "FAILED", "setState(UP): ${e.message}")   // ✅ NEW
                    NotificationErrorLogger.log(this@MyVpnService, "connect/setStateUp", e, "config=$currentConfigName")
                    try { VpnStateBus.emit("error", "فشل النفق: ${e.message}") } catch (_: Throwable) {}
                    updateNotification("فشل الاتصال — اضغط لإعادة المحاولة")
                    tunnel = null
                    lastArgs = null
                    currentConfigName = null
                }
            } catch (e: Throwable) {
                Log.e(TAG, "connect failed", e)
                VpnLogger.error(TAG, "connect outer failed", e)   // ✅ NEW
                VpnLogger.state("CONNECTING", "FAILED", "outer: ${e.message}")   // ✅ NEW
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
                isConnecting = false
            }
        }
    }

    internal fun reconnect() {
        Log.d(TAG, "reconnect()")
        VpnLogger.log(TAG, "reconnect()")   // ✅ NEW
        val args = lastArgs ?: run {
            Log.w(TAG, "reconnect: no lastArgs — trying saved config")
            VpnLogger.log(TAG, "reconnect: no lastArgs — trying saved config")   // ✅ NEW
            NotificationErrorLogger.log(this, "reconnect", null, "no lastArgs")
            attemptAutoReconnect()
            return
        }

        try {
            tunnel?.let { t -> backend?.setState(t, Tunnel.State.DOWN, null) }
        } catch (e: Throwable) {
            Log.w(TAG, "reconnect: down failed", e)
            VpnLogger.error(TAG, "reconnect setStateDown failed", e)   // ✅ NEW
            NotificationErrorLogger.log(this, "reconnect/setStateDown", e)
        }
        tunnel = null

        connect(args)
    }

    private fun buildConfig(args: Map<String, Any>): Config {
        Log.d(TAG, "بناء إعدادات WireGuard...")
        VpnLogger.log(TAG, "buildConfig: building WireGuard config")   // ✅ NEW

        fun req(key: String): String {
            val v = args[key] as? String
            if (v.isNullOrBlank()) throw IllegalArgumentException("missing/empty: $key")
            return v.trim()
        }

        val privateKey = req("privateKey")
        val address = req("address")
        val dns = (args["dns"] as? String)?.trim().takeUnless { it.isNullOrEmpty() }
            ?: "1.1.1.1"
        val peerPublicKey = req("peerPublicKey")
        val endpoint = req("endpoint")
        val allowedIps = req("allowedIps")

        val keepalive: Int = when (val v = args["persistentKeepalive"]) {
            is Int -> v
            is Long -> v.toInt()
            is Double -> v.toInt()
            is String -> v.toIntOrNull()
                ?: throw IllegalArgumentException("invalid keepalive: $v")
            null -> throw IllegalArgumentException("missing: persistentKeepalive")
            else -> throw IllegalArgumentException("unexpected keepalive type: ${v::class}")
        }

        val mtu: Int = when (val v = args["mtu"]) {
            is Int -> v
            is Long -> v.toInt()
            is Double -> v.toInt()
            is String -> v.toIntOrNull() ?: 1280
            null -> 1280
            else -> 1280
        }

        Log.d(TAG, "MTU: $mtu, Keepalive: $keepalive")
        VpnLogger.log(TAG, "buildConfig: MTU=$mtu Keepalive=$keepalive dns=$dns endpoint=$endpoint")   // ✅ NEW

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

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("My VPN")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.ic_lock_lock)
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
            VpnLogger.log(TAG, "startForegroundSafe sdk=${Build.VERSION.SDK_INT}")   // ✅ NEW
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(
                    NOTIF_ID, n,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
                )
            } else {
                startForeground(NOTIF_ID, n)
            }
            VpnLogger.log(TAG, "startForegroundSafe: OK")   // ✅ NEW
        } catch (e: Throwable) {
            VpnLogger.error(TAG, "startForegroundSafe FAILED", e)   // ✅ NEW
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
                    VpnLogger.log(TAG, "updateNotification: POST_NOTIFICATIONS not granted")   // ✅ NEW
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
            VpnLogger.error(TAG, "updateNotification failed: $text", e)   // ✅ NEW
            NotificationErrorLogger.log(this, "updateNotification", e, "text=$text")
            try { VpnStateBus.emit("error", "فشل تحديث الإشعار: ${e.message}") } catch (_: Throwable) {}
        }
    }

    private fun stopForegroundCompat(removeNotification: Boolean = true) {
        try {
            VpnLogger.log(TAG, "stopForegroundCompat removeNotification=$removeNotification")   // ✅ NEW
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
            VpnLogger.error(TAG, "stopForegroundCompat failed", e)   // ✅ NEW
            NotificationErrorLogger.log(this, "stopForegroundCompat", e)
        }
    }
}

// ------------------------------------------------------------------
// WgTunnel — يبلغ MyVpnService بحالة النفق
// ------------------------------------------------------------------
class WgTunnel(
    private val configName: String = "VPN Config"
) : Tunnel {
    @Volatile private var _state: Tunnel.State = Tunnel.State.DOWN

    override fun getName(): String = configName

    override fun onStateChange(newState: Tunnel.State) {
        val prev = _state.name
        _state = newState
        MyVpnService.setTunnelState(newState)  // مزامنة لـ probeHealth

        Log.d("VPN_TAG", "WgTunnel[$configName].onStateChange → $newState")
        VpnLogger.state(prev, newState.name, "WgTunnel[$configName].onStateChange")   // ✅ NEW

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
