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
    }

    override fun onCreate() {
        super.onCreate()
        instance = this
        Log.d(TAG, "MyVpnApp.onCreate (pkg=$packageName, sdk=${Build.VERSION.SDK_INT})")

        // 1. قنوات الإشعارات أولاً (قبل أي شيء قد يظهر إشعاراً)
        safeInit("NotificationChannels") { createNotificationChannels() }

        // 2. VpnStateBus
        safeInit("VpnStateBus") {
            VpnStateBus.init(this)
        }

        // 3. متتبع دورة حياة التطبيق
        safeInit("ProcessLifecycle") {
            ProcessLifecycleOwner.get().lifecycle.addObserver(
                object : DefaultLifecycleObserver {
                    override fun onStart(owner: LifecycleOwner) {
                        Log.d(TAG, "AppLifecycle → foreground")
                        AppLifecycle.onForeground()
                    }

                    override fun onStop(owner: LifecycleOwner) {
                        Log.d(TAG, "AppLifecycle → background")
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
                ServiceRestartReceiver.scheduleAlarm(this, 1)
            }
        }
    }

    // ============================================================
    // قنوات الإشعارات
    // ============================================================
    private fun createNotificationChannels() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val nm = getSystemService(NotificationManager::class.java) ?: return

        // قناة VPN الدائمة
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

        // قناة الصيانة (MIN: لا صوت ولا ظهور)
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
    }

    // ============================================================
    // JobScheduler — مراقب دوري كل 15 دقيقة
    // ============================================================
    fun ensureWatchdogScheduled() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.LOLLIPOP) return
        try {
            val js = getSystemService(Context.JOB_SCHEDULER_SERVICE) as JobScheduler

            // إن كان مجدولاً بالفعل، لا نعيد الجدولة
            val pending = js.allPendingJobs?.any { it.id == JOB_ID_WATCHDOG } == true
            if (pending) {
                Log.d(TAG, "Watchdog already scheduled")
                return
            }

            val component = ComponentName(this, BootJobService::class.java)
            val info = JobInfo.Builder(JOB_ID_WATCHDOG, component)
                .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                .setPersisted(true)                       // يبقى بعد الإقلاع
                .setPeriodic(15 * 60 * 1000L)             // الحد الأدنى المسموح
                .setOverrideDeadline(20 * 60 * 1000L)
                .build()

            val result = js.schedule(info)
            Log.d(TAG, "Watchdog scheduled result=$result")
        } catch (e: Throwable) {
            Log.e(TAG, "Failed to schedule watchdog", e)
        }
    }

    fun cancelWatchdog() {
        try {
            val js = getSystemService(Context.JOB_SCHEDULER_SERVICE) as JobScheduler
            js.cancel(JOB_ID_WATCHDOG)
            Log.d(TAG, "Watchdog cancelled")
        } catch (e: Throwable) {
            Log.w(TAG, "cancelWatchdog failed", e)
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
            true
        }
    }

    fun setAutoStart(enabled: Boolean) {
        try {
            getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
                .edit().putBoolean(KEY_AUTO_START, enabled).apply()
            Log.d(TAG, "auto_start=$enabled")
        } catch (e: Throwable) {
            Log.w(TAG, "setAutoStart failed", e)
        }
    }

    fun recordStartAttempt() {
        try {
            getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
                .edit()
                .putLong(KEY_LAST_START_ATTEMPT, System.currentTimeMillis())
                .apply()
        } catch (_: Throwable) {}
    }

    fun recordStopReason(reason: String) {
        try {
            getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
                .edit()
                .putString(KEY_LAST_STOP_REASON, reason)
                .apply()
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
        }
    }
}
