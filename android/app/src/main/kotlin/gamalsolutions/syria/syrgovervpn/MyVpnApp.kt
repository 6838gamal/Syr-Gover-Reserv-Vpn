package gamalsolutions.syria.syrgovervpn

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.job.JobInfo
import android.app.job.JobScheduler
import android.content.ComponentName
import android.content.Context
import android.os.Build
import android.util.Log
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner

class MyVpnApp : Application() {

    companion object {
        private const val TAG = "VPN_TAG"

        // مفاتيح SharedPreferences الموحّدة
        const val PREFS_NAME = "vpn_prefs"
        const val KEY_AUTO_START = "auto_start"
        const val KEY_LAST_START_ATTEMPT = "last_start_attempt"
        const val KEY_LAST_STOP_REASON = "last_stop_reason"

        // JobScheduler ID
        const val JOB_ID_WATCHDOG = 3001

        @Volatile
        var instance: MyVpnApp? = null
            private set

        // ✅ NEW: مراقبو الشبكة والصحة — متاحان عالمياً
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

        // ✅ NEW: تهيئة المسجل أولاً — قبل أي شيء آخر
        //    (حتى لو فشل شيء بعده، نريد تسجيله)
        safeInit("VpnLogger") {
            VpnLogger.init(this)
            VpnLogger.log(TAG, "MyVpnApp.onCreate (pkg=$packageName, sdk=${Build.VERSION.SDK_INT})")
        }

        Log.d(TAG, "MyVpnApp.onCreate (pkg=$packageName, sdk=${Build.VERSION.SDK_INT})")

        // ✅ NEW: التقاط أي انهيار غير معالج — أهم شيء للتشخيص
        safeInit("GlobalExceptionHandler") { setupGlobalExceptionHandler() }

        // 1. قنوات الإشعارات أولاً (قبل أي شيء قد يظهر إشعاراً)
        safeInit("NotificationChannels") { createNotificationChannels() }

        // 2. VpnStateBus
        safeInit("VpnStateBus") {
            VpnStateBus.init(this)
        }

        // ✅ NEW: مراقب الشبكة (Wi-Fi / Cellular / القطع)
        safeInit("NetworkMonitor") {
            val nm = NetworkMonitor(this)
            nm.start()
            networkMonitor = nm
            VpnLogger.log(TAG, "NetworkMonitor started")
        }

        // ✅ NEW: مراقب صحة VPN (كل 30 ثانية)
        safeInit("VpnHealthMonitor") {
            val nm = networkMonitor ?: NetworkMonitor(this).also { it.start(); networkMonitor = it }
            val hm = VpnHealthMonitor(this, nm)
            hm.start(30_000L)
            healthMonitor = hm
            VpnLogger.log(TAG, "VpnHealthMonitor started")
        }

        // 3. متتبع دورة حياة التطبيق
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

        // 4. جدولة JobScheduler للمراقبة الدورية (15 دقيقة)
        safeInit("WatchdogSchedule") { ensureWatchdogScheduled() }

        // 5. إن كان auto_start مفعّلاً، حاول تشغيل VPN الآن
        //    (مفيد عند فتح التطبيق بعد إعادة تشغيل الجهاز بدون استلام BOOT)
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
    // ✅ NEW: التقاط الاستثناءات غير المعالجة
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
                // نسجل أيضاً في logcat لسهولة adb logcat
                Log.e(TAG, "UNCAUGHT EXCEPTION in thread ${thread.name}", throwable)
            } catch (_: Throwable) {}
            // استدعِ المعالج الافتراضي (ليُغلق التطبيق بشكل طبيعي)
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
    // JobScheduler — مراقب دوري كل 15 دقيقة
    // ============================================================
    fun ensureWatchdogScheduled() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.LOLLIPOP) return
        try {
            val js = getSystemService(Context.JOB_SCHEDULER_SERVICE) as JobScheduler

            val pending = js.allPendingJobs?.any { it.id == JOB_ID_WATCHDOG } == true
            if (pending) {
                Log.d(TAG, "Watchdog already scheduled")
                return
            }

            val component = ComponentName(this, BootJobService::class.java)
            val info = JobInfo.Builder(JOB_ID_WATCHDOG, component)
                .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                .setPersisted(true)
                .setPeriodic(15 * 60 * 1000L)
                .setOverrideDeadline(20 * 60 * 1000L)
                .build()

            val result = js.schedule(info)
            Log.d(TAG, "Watchdog scheduled result=$result")
            VpnLogger.log(TAG, "Watchdog scheduled result=$result")
        } catch (e: Throwable) {
            Log.e(TAG, "Failed to schedule watchdog", e)
            VpnLogger.error(TAG, "Failed to schedule watchdog", e)
        }
    }

    fun cancelWatchdog() {
        try {
            val js = getSystemService(Context.JOB_SCHEDULER_SERVICE) as JobScheduler
            js.cancel(JOB_ID_WATCHDOG)
            Log.d(TAG, "Watchdog cancelled")
            VpnLogger.log(TAG, "Watchdog cancelled")
        } catch (e: Throwable) {
            Log.w(TAG, "cancelWatchdog failed", e)
            VpnLogger.error(TAG, "cancelWatchdog failed", e)
        }
    }

    // ============================================================
    // SharedPreferences helpers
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
            // ✅ NEW: سجل في الملف أيضاً
            try {
                VpnLogger.error("MyVpnApp.safeInit", "$name failed", e)
            } catch (_: Throwable) {
                // VpnLogger قد لا يكون مهيأً بعد — تجاهل
            }
        }
    }
}
