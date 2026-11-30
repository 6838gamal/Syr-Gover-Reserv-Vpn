package gamalsolutions.syria.syrgovervpn

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.util.Log

/**
 * يعيد تشغيل خدمة VPN بعد فترة محددة عبر AlarmManager.
 * يُستخدم من:
 *  - MyVpnService.onTaskRemoved()  → scheduleAlarm(1)
 *  - MyVpnService.onDestroy()       → scheduleAlarm(1)
 *  - MyVpnService.onRevoke()        → scheduleAlarm(60)
 *  - BootReceiver (فشل البدء)      → scheduleAlarm(2)
 *  - MainActivity (من Dart)         → scheduleRestart
 */
class ServiceRestartReceiver : BroadcastReceiver() {

    companion object {
        private const val TAG = "VPN_TAG"
        const val ACTION = "gamalsolutions.syria.syrgovervpn.ACTION_RESTART_VPN"
        private const val REQ_CODE = 2001

        /**
         * جدولة إعادة تشغيل بعد [minutes] دقيقة.
         * - تستخدم setExactAndAllowWhileIdle لتجاوز Doze (إن توفرت الصلاحية).
         * - وإلا setAndAllowWhileIdle.
         * - PendingIntent بـ FLAG_IMMUTABLE + FLAG_UPDATE_CURRENT.
         */
        fun scheduleAlarm(context: Context, minutes: Int) {
            val appContext = context.applicationContext
            val am = appContext.getSystemService(Context.ALARM_SERVICE) as AlarmManager
            val pi = pendingIntent(appContext)
            val triggerAt = System.currentTimeMillis() + minutes.coerceAtLeast(1) * 60_000L

            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                    am.canScheduleExactAlarms()) {
                    am.setExactAndAllowWhileIdle(
                        AlarmManager.RTC_WAKEUP, triggerAt, pi
                    )
                    Log.d(TAG, "Restart alarm (exact) scheduled in $minutes min")
                } else {
                    am.setAndAllowWhileIdle(
                        AlarmManager.RTC_WAKEUP, triggerAt, pi
                    )
                    Log.d(TAG, "Restart alarm (inexact) scheduled in $minutes min")
                }
            } catch (e: Throwable) {
                Log.e(TAG, "scheduleAlarm failed", e)
                NotificationErrorLogger.log(appContext, "ServiceRestartReceiver/scheduleAlarm", e)
            }
        }

        /**
         * إلغاء أي إعادة تشغيل مجدولة.
         * يُستدعى من MyVpnService.onCreate() عند عودة الخدمة للعمل.
         */
        fun cancelAlarm(context: Context) {
            val appContext = context.applicationContext
            try {
                val am = appContext.getSystemService(Context.ALARM_SERVICE) as AlarmManager
                am.cancel(pendingIntent(appContext))
                Log.d(TAG, "Restart alarm cancelled")
            } catch (e: Throwable) {
                Log.w(TAG, "cancelAlarm failed", e)
            }
        }

        private fun pendingIntent(context: Context): PendingIntent {
            val intent = Intent(context, ServiceRestartReceiver::class.java).apply {
                action = ACTION
            }
            return PendingIntent.getBroadcast(
                context,
                REQ_CODE,
                intent,
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
        }
    }

    override fun onReceive(context: Context, intent: Intent) {
        Log.i(TAG, "ServiceRestartReceiver fired: action=${intent.action}")

        val appContext = context.applicationContext
        val app = appContext as? MyVpnApp

        // ✅ فحص auto_start
        if (app?.isAutoStartEnabled() != true) {
            Log.i(TAG, "ServiceRestartReceiver: auto_start disabled — skip")
            return
        }

        // ✅ فحص وجود إعدادات محفوظة (وإلا لا معنى لإعادة التشغيل)
        val hasConfig = try {
            ConfigPersistence.loadLastConfig(appContext) != null
        } catch (e: Throwable) {
            Log.w(TAG, "loadLastConfig failed", e)
            false
        }
        if (!hasConfig) {
            Log.i(TAG, "ServiceRestartReceiver: no saved config — skip")
            return
        }

        // ✅ فحص صلاحية VPN
        if (android.net.VpnService.prepare(appContext) != null) {
            Log.w(TAG, "ServiceRestartReceiver: VPN permission missing — skip")
            NotificationErrorLogger.log(
                appContext, "ServiceRestartReceiver/noVpnPermission", null,
                "prepare() returned non-null"
            )
            return
        }

        // ✅ فحص إذا كانت الخدمة تعمل بالفعل (لا داعي لإعادة التشغيل)
        if (MyVpnService.isRunning) {
            Log.i(TAG, "ServiceRestartReceiver: VPN service already running — skip")
            return
        }

        // ✅ ابدأ الخدمة
        val svc = Intent(appContext, MyVpnService::class.java).apply {
            action = MyVpnService.ACTION_START
        }
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                appContext.startForegroundService(svc)
            } else {
                appContext.startService(svc)
            }
            app?.recordStartAttempt()
            Log.i(TAG, "ServiceRestartReceiver: VPN service started")
        } catch (e: Throwable) {
            Log.e(TAG, "ServiceRestartReceiver: start failed", e)
            NotificationErrorLogger.log(appContext, "ServiceRestartReceiver/start", e)

            // ✅ شبكة أمان: أعد الجدولة بعد 5 دقائق
            try {
                scheduleAlarm(appContext, 5)
                Log.i(TAG, "ServiceRestartReceiver: rescheduled in 5min")
            } catch (_: Throwable) {}
        }
    }
}
