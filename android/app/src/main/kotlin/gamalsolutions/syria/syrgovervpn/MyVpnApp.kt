package gamalsolutions.syria.syrgovervpn

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.job.JobScheduler
import android.content.Context
import android.os.Build
import android.util.Log
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner

class MyVpnApp : Application() {

    companion object {
        private const val TAG = "VPN_TAG"

        // مفاتيح SharedPreferences الموحّدة — مصدر واحد للحقيقة
        const val PREFS_NAME = "vpn_prefs"
        const val KEY_AUTO_START = "auto_start"
        const val KEY_LAST_START_ATTEMPT = "last_start_attempt"
        const val KEY_LAST_STOP_REASON = "last_stop_reason"

        // JobScheduler ID
        const val JOB_ID_WATCHDOG = 3001

        @Volatile
        var instance: MyVpnApp? = null
            private set

        @Volatile
        var networkMonitor: NetworkMonitor? = null
            private set

        @Volatile
        var healthMonitor: VpnHealthMonitor? = null
            private set
    }

    override fun onCreate() {
        super.onCreate()
        instance = this

        // تهيئة المسجل أولاً
        safeInit("VpnLogger") {
            VpnLogger.init(this)
            VpnLogger.log(TAG, "MyVpnApp.onCreate (pkg=$packageName, sdk=${Build.VERSION.SDK_INT})")
        }

        Log.d(TAG, "MyVpnApp.onCreate (pkg=$packageName, sdk=${Build.VERSION.SDK_INT})")

        // التقاط أي انهيار غير معالج
        safeInit("GlobalExceptionHandler") { setupGlobalExceptionHandler() }

        // 1. قنوات الإشعارات
        safeInit("NotificationChannels") { createNotificationChannels() }

        // 2. VpnStateBus
        safeInit("VpnStateBus") {
            VpnStateBus.init(this)
        }

        // 3. مراقب الشبكة
        safeInit("NetworkMonitor") {
            val nm = NetworkMonitor(this)
            nm.start()
            networkMonitor = nm
            VpnLogger.log(TAG, "NetworkMonitor started")
        }

        // 4. مراقب صحة VPN
        safeInit("VpnHealthMonitor") {
            val nm = networkMonitor ?: NetworkMonitor(this).also { it.start(); networkMonitor = it }
            val hm = VpnHealthMonitor(this, nm)
            hm.start(30_000L)
            healthMonitor = hm
            VpnLogger.log(TAG, "VpnHealthMonitor started")
        }

        // 5. متتبع دورة حياة التطبيق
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
                        // عند الانتقال للخلفية: تأكد من أن المراقب مجدول
                        ensureWatchdogScheduled()
                    }
                }
            )
        }

        // 6. جدولة JobScheduler للمراقبة الدورية
        safeInit("WatchdogSchedule") { ensureWatchdogScheduled() }

        // 7. إن كان auto_start مفعّلاً، حاول تشغيل VPN الآن
        safeInit("AutoStartOnAppCreate") {
            if (isAutoStartEnabled()) {
                Log.d(TAG, "auto_start enabled — scheduling immediate restart check")
                VpnLogger.log(TAG, "auto_start enabled — scheduling restart check")
                ServiceRestartReceiver.scheduleAlarm(this, 1)
            }
        }

        VpnLogger.log(TAG, "MyVpnApp.onCreate completed")
    }

    // ============================================================
    // التقاط الاستثناءات غير المعالجة
    // ============================================================
    private fun setupGlobalExceptionHandler() {
        val defaultHandler = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            try {
                VpnLogger.error(
                    "UNCAUGHT",
                    "Thread=${thread.name} | ${throwable.javaClass.simpleName}: ${throwable.message}",
                    throwable
                )
                VpnLogger.log("UNCAUGHT", "App will crash — see errors log")
                Log.e(TAG, "UNCAUGHT EXCEPTION in thread ${thread.name}", throwable)
            } catch (_: Throwable) {}
            defaultHandler?.uncaughtException(thread, throwable)
        }
        Log.d(TAG, "Global exception handler installed")
    }

    // ============================================================
    // قنوات الإشعارات
    // ============================================================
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

    // ============================================================
    // JobScheduler — تفويض إلى BootJobService (مصدر واحد)
    // ============================================================
    /**
     * ✅ تم الإصلاح: تفويض كامل إلى BootJobService.schedule()
     *    وإرجاع Boolean حقيقي بدلاً من تجاهل النتيجة.
     */
    fun ensureWatchdogScheduled(): Boolean {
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

    // ============================================================
    // SharedPreferences helpers — مصدر واحد للحقيقة
    // ============================================================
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

    // ============================================================
    // Utility: تنفيذ آمن مع تسجيل الخطأ
    // ============================================================
    private inline fun safeInit(name: String, block: () -> Unit) {
        try {
            block()
        } catch (e: Throwable) {
            Log.e(TAG, "$name failed: ${e.javaClass.simpleName}: ${e.message}", e)
            try {
                VpnLogger.error("MyVpnApp.safeInit", "$name failed", e)
            } catch (_: Throwable) {}
        }
    }
}
