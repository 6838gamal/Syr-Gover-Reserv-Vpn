package gamalsolutions.syria.syrgovervpn

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.os.Build
import android.util.Log
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import com.wireguard.android.backend.Tunnel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import java.util.concurrent.atomic.AtomicInteger

class MyVpnApp : Application() {

    companion object {
        private const val TAG = "VPN_TAG"

        const val PREFS_NAME = "vpn_prefs"
        const val KEY_AUTO_START = "auto_start"
        const val KEY_LAST_START_ATTEMPT = "last_start_attempt"
        const val KEY_LAST_STOP_REASON = "last_stop_reason"

        const val JOB_ID_WATCHDOG = 3001

        @Volatile var instance: MyVpnApp? = null
            private set

        @Volatile var networkMonitor: NetworkMonitor? = null
            private set

        @Volatile var healthMonitor: VpnHealthMonitor? = null
            private set
    }

    val ioScope = CoroutineScope(Dispatchers.IO + SupervisorJob())

    private val initErrors = AtomicInteger(0)

    override fun onCreate() {
        super.onCreate()
        instance = this

        safeInit("VpnLogger") {
            VpnLogger.init(this)
            VpnLogger.log(TAG, "MyVpnApp.onCreate (pkg=$packageName, sdk=${Build.VERSION.SDK_INT})")
        }

        Log.d(TAG, "MyVpnApp.onCreate (pkg=$packageName, sdk=${Build.VERSION.SDK_INT})")

        safeInit("GlobalExceptionHandler") { setupGlobalExceptionHandler() }

        safeInit("NotificationChannels") { createNotificationChannels() }

        safeInit("VpnStateBus") { VpnStateBus.init(this) }

        safeInit("NetworkMonitor") {
            val nm = NetworkMonitor(this)
            nm.start()
            networkMonitor = nm
            VpnLogger.log(TAG, "NetworkMonitor started")
        }

        safeInit("VpnHealthMonitor") {
            val nm = networkMonitor
            if (nm == null) {
                VpnLogger.log(TAG, "VpnHealthMonitor: NetworkMonitor not available — skipping")
                return@safeInit
            }
            val hm = VpnHealthMonitor(this, nm)
            hm.start(30_000L)  // ✅ 30 ثانية (أقل نشاطاً)
            healthMonitor = hm
            VpnLogger.log(TAG, "VpnHealthMonitor started")
        }

        safeInit("ProcessLifecycle") {
            ProcessLifecycleOwner.get().lifecycle.addObserver(
                object : DefaultLifecycleObserver {
                    override fun onStart(owner: LifecycleOwner) {
                        Log.d(TAG, "AppLifecycle → foreground")
                        VpnLogger.log(TAG, "AppLifecycle → foreground")
                        AppLifecycle.onForeground()
                    }

                    override fun onStop(owner: LifecycleOwner) {
                        Log.d(TAG, "AppLifecycle → background")
                        VpnLogger.log(TAG, "AppLifecycle → background")
                        AppLifecycle.onBackground()
                        if (isAutoStartEnabled()) {
                            ensureWatchdogScheduled()
                            // ✅ إذا VPN لا يعمل، أعد تشغيله فوراً
                            val vpnUp = try {
                                MyVpnService.isRunning && MyVpnService.currentTunnelState == Tunnel.State.UP
                            } catch (_: Throwable) { false }
                            if (!vpnUp) {
                                try {
                                    val svc = Intent(this@MyVpnApp, MyVpnService::class.java).apply {
                                        action = MyVpnService.ACTION_START
                                    }
                                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                                        startForegroundService(svc)
                                    } else {
                                        startService(svc)
                                    }
                                    Log.d(TAG, "AppLifecycle.onStop: VPN not UP — restart dispatched")
                                    VpnLogger.log(TAG, "AppLifecycle.onStop: VPN not UP — restart dispatched")
                                } catch (e: Throwable) {
                                    Log.w(TAG, "AppLifecycle.onStop: restart failed", e)
                                    VpnLogger.error(TAG, "AppLifecycle.onStop: restart failed", e)
                                }
                            } else {
                                Log.d(TAG, "AppLifecycle.onStop: VPN still UP — no restart needed")
                                VpnLogger.log(TAG, "AppLifecycle.onStop: VPN still UP — no restart needed")
                            }
                            // ✅ جدول scheduleAlarm(100ms) كشبكة أمان
                            try {
                                ServiceRestartReceiver.scheduleAlarm(this@MyVpnApp, 100L)
                                Log.d(TAG, "AppLifecycle.onStop: alarm(100ms) scheduled (safety net)")
                                VpnLogger.log(TAG, "AppLifecycle.onStop: alarm(100ms) scheduled")
                            } catch (e: Throwable) {
                                Log.w(TAG, "AppLifecycle.onStop: scheduleAlarm failed", e)
                                VpnLogger.error(TAG, "AppLifecycle.onStop: scheduleAlarm failed", e)
                            }
                        }
                    }
                }
            )
        }

        safeInit("WatchdogSchedule") { ensureWatchdogScheduled() }

        safeInit("AutoStartOnAppCreate") {
            if (isAutoStartEnabled()) {
                Log.d(TAG, "auto_start enabled — scheduling immediate restart check")
                VpnLogger.log(TAG, "auto_start enabled — scheduling restart check")
                ServiceRestartReceiver.scheduleAlarm(this, 1_000L)
            }
        }

        VpnLogger.log(TAG, "MyVpnApp.onCreate completed (initErrors=${initErrors.get()})")
    }

    private fun setupGlobalExceptionHandler() {
        val defaultHandler = Thread.getDefaultUncaughtExceptionHandler()
        if (defaultHandler is MyUncaughtExceptionHandler) {
            Log.w(TAG, "Global exception handler already installed — skip")
            return
        }
        Thread.setDefaultUncaughtExceptionHandler(MyUncaughtExceptionHandler(defaultHandler))
        Log.d(TAG, "Global exception handler installed")
    }

    private class MyUncaughtExceptionHandler(
        private val delegate: Thread.UncaughtExceptionHandler?
    ) : Thread.UncaughtExceptionHandler {
        override fun uncaughtException(thread: Thread, throwable: Throwable) {
            try {
                VpnLogger.error(
                    "UNCAUGHT",
                    "Thread=${thread.name} | ${throwable.javaClass.simpleName}: ${throwable.message}",
                    throwable
                )
                VpnLogger.log("UNCAUGHT", "App will crash — see errors log")
                Log.e("VPN_TAG", "UNCAUGHT EXCEPTION in thread ${thread.name}", throwable)
            } catch (_: Throwable) {}
            delegate?.uncaughtException(thread, throwable)
        }
    }

    private fun createNotificationChannels() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val nm = getSystemService(NotificationManager::class.java) ?: return

        val vpnChannel = NotificationChannel(
            VpnNotificationHelper.CHANNEL_ID,
            "VPN Connection",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "Persistent notification while VPN is active"
            setShowBadge(false)
            enableLights(false)
            enableVibration(false)
            setSound(null, null)
            lockscreenVisibility = android.app.Notification.VISIBILITY_PUBLIC
        }
        nm.createNotificationChannel(vpnChannel)

        val maintChannel = NotificationChannel(
            VpnNotificationHelper.MAINT_CHANNEL_ID,
            "Service Maintenance",
            NotificationManager.IMPORTANCE_MIN
        ).apply {
            description = "Background restart notifications"
            setShowBadge(false)
            enableLights(false)
            enableVibration(false)
            setSound(null, null)
        }
        nm.createNotificationChannel(maintChannel)

        Log.d(TAG, "Notification channels created")
        VpnLogger.log(TAG, "Notification channels created")
    }

    fun ensureWatchdogScheduled(): Boolean {
        if (!isAutoStartEnabled()) {
            Log.d(TAG, "ensureWatchdogScheduled: auto_start disabled — skip")
            VpnLogger.log(TAG, "ensureWatchdogScheduled: auto_start disabled — skip")
            return false
        }
        return try {
            BootJobService.schedule(this)
            true
        } catch (e: Throwable) {
            Log.e(TAG, "Failed to schedule watchdog", e)
            VpnLogger.error(TAG, "Failed to schedule watchdog", e)
            false
        }
    }

    fun cancelWatchdog() {
        try {
            BootJobService.cancel(this)
            Log.d(TAG, "Watchdog cancelled")
            VpnLogger.log(TAG, "Watchdog cancelled")
        } catch (e: Throwable) {
            Log.w(TAG, "cancelWatchdog failed", e)
            VpnLogger.error(TAG, "cancelWatchdog failed", e)
        }
    }

    fun isAutoStartEnabled(): Boolean {
        return try {
            getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
                .getBoolean(KEY_AUTO_START, true)
        } catch (e: Throwable) {
            Log.w(TAG, "isAutoStartEnabled failed", e)
            VpnLogger.error(TAG, "isAutoStartEnabled failed", e)
            true
        }
    }

    fun setAutoStart(enabled: Boolean) {
        try {
            getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
                .edit().putBoolean(KEY_AUTO_START, enabled).apply()
            Log.d(TAG, "auto_start=$enabled")
            VpnLogger.log(TAG, "auto_start=$enabled")
        } catch (e: Throwable) {
            Log.w(TAG, "setAutoStart failed", e)
            VpnLogger.error(TAG, "setAutoStart failed", e)
        }
    }

    fun recordStartAttempt() {
        try {
            getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
                .edit()
                .putLong(KEY_LAST_START_ATTEMPT, System.currentTimeMillis())
                .apply()
            VpnLogger.log(TAG, "recordStartAttempt")
        } catch (_: Throwable) {}
    }

    fun recordStopReason(reason: String) {
        try {
            getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
                .edit()
                .putString(KEY_LAST_STOP_REASON, reason)
                .apply()
            VpnLogger.log(TAG, "recordStopReason=$reason")
        } catch (_: Throwable) {}
    }

    fun getLastStartAttempt(): Long {
        return try {
            getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
                .getLong(KEY_LAST_START_ATTEMPT, 0L)
        } catch (_: Throwable) { 0L }
    }

    fun getLastStopReason(): String? {
        return try {
            getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
                .getString(KEY_LAST_STOP_REASON, null)
        } catch (_: Throwable) { null }
    }

    fun getInitErrorCount(): Int = initErrors.get()

    private inline fun safeInit(name: String, block: () -> Unit) {
        try {
            block()
        } catch (e: Throwable) {
            initErrors.incrementAndGet()
            Log.e(TAG, "$name failed: ${e.javaClass.simpleName}: ${e.message}", e)
            try {
                VpnLogger.error("MyVpnApp.safeInit", "$name failed", e)
            } catch (_: Throwable) {}
        }
    }
}
