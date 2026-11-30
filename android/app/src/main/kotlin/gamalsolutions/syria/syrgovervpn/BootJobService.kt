package gamalsolutions.syria.syrgovervpn

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Build
import android.util.Log

/**
 * JobService يفحص كل ~15 دقيقة إن كانت خدمة VPN تعمل،
 * ويعيد تشغيلها إن لم تكن.
 *
 * - persisted: يبقى بعد الإقلاع.
 * - periodic: كل 15 دقيقة (الحد الأدنى).
 * - overrideDeadline: 30 ثانية → يضمن التنفيذ السريع حتى في Doze.
 *
 * يُفعّل من MyVpnApp.ensureWatchdogScheduled() (المستدعى من
 * BackgroundBootstrap.scheduleJobWatchdog() في Dart).
 */
class BootJobService : JobService() {

    companion object {
        private const val TAG = "VPN_TAG"
        const val JOB_ID = 3001

        // ✅ الحد الأدنى المسموح من JobScheduler
        private const val PERIOD_MS = 15 * 60 * 1000L          // 15 دقيقة
        private const val OVERRIDE_DEADLINE_MS = 30 * 1000L     // 30 ثانية

        /**
         * جدولة المراقب الدوري.
         * آمنة للاستدعاء عدة مرات (تتحقق من وجود Job مجدول مسبقاً).
         */
        fun schedule(context: Context) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.LOLLIPOP) {
                Log.w(TAG, "JobScheduler requires API 21+")
                return
            }

            try {
                val appContext = context.applicationContext
                val js = appContext.getSystemService(Context.JOB_SCHEDULER_SERVICE) as JobScheduler

                // ✅ لا تعيد الجدولة إذا كان موجوداً
                val pending = js.allPendingJobs?.any { it.id == JOB_ID } == true
                if (pending) {
                    Log.d(TAG, "BootJobService: already scheduled")
                    return
                }

                val component = ComponentName(appContext, BootJobService::class.java)
                val info = JobInfo.Builder(JOB_ID, component)
                    .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                    .setPersisted(true)                       // ✅ يبقى بعد الإقلاع
                    .setPeriodic(PERIOD_MS)                   // كل 15 دقيقة
                    .setOverrideDeadline(OVERRIDE_DEADLINE_MS) // أول تنفيذ خلال 30 ثانية
                    .build()

                val result = js.schedule(info)
                Log.d(TAG, "BootJobService.schedule result=$result")
            } catch (e: Throwable) {
                Log.e(TAG, "BootJobService.schedule failed", e)
                NotificationErrorLogger.log(
                    context, "BootJobService/schedule", e
                )
            }
        }

        /**
         * إلغاء المراقب.
         */
        fun cancel(context: Context) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.LOLLIPOP) return
            try {
                val js = context.getSystemService(Context.JOB_SCHEDULER_SERVICE) as JobScheduler
                js.cancel(JOB_ID)
                Log.d(TAG, "BootJobService.cancel: job cancelled")
            } catch (e: Throwable) {
                Log.w(TAG, "BootJobService.cancel failed", e)
            }
        }

        /**
         * إجبار تنفيذ فوري (يتجاوز الجدولة).
         * يمكن استخدامه من MainActivity عند الحاجة.
         */
        fun scheduleNow(context: Context) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.LOLLIPOP) return
            try {
                val appContext = context.applicationContext
                val js = appContext.getSystemService(Context.JOB_SCHEDULER_SERVICE) as JobScheduler
                js.cancel(JOB_ID)   // ألغِ القديم أولاً

                val component = ComponentName(appContext, BootJobService::class.java)
                val info = JobInfo.Builder(JOB_ID, component)
                    .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                    .setOverrideDeadline(5_000L)   // 5 ثوانٍ
                    .build()

                js.schedule(info)
                Log.d(TAG, "BootJobService.scheduleNow: job scheduled for ~5s")
            } catch (e: Throwable) {
                Log.w(TAG, "BootJobService.scheduleNow failed", e)
            }
        }
    }

    override fun onStartJob(params: JobParameters?): Boolean {
        Log.d(TAG, "BootJobService.onStartJob")

        try {
            val app = applicationContext as? MyVpnApp

            // ✅ فحص auto_start
            if (app?.isAutoStartEnabled() != true) {
                Log.i(TAG, "BootJobService: auto_start disabled — skip")
                return false
            }

            // ✅ الخدمة تعمل بالفعل؟ لا داعي
            if (MyVpnService.isRunning) {
                Log.i(TAG, "BootJobService: VPN already running — skip")
                return false
            }

            // ✅ إعدادات محفوظة؟
            val hasConfig = try {
                ConfigPersistence.loadLastConfig(this) != null
            } catch (_: Throwable) { false }
            if (!hasConfig) {
                Log.i(TAG, "BootJobService: no saved config — skip")
                return false
            }

            // ✅ صلاحية VPN؟
            if (android.net.VpnService.prepare(this) != null) {
                Log.w(TAG, "BootJobService: VPN permission missing — skip")
                NotificationErrorLogger.log(
                    this, "BootJobService/noVpnPermission", null,
                    "prepare() returned non-null"
                )
                return false
            }

            // ✅ شغّل الخدمة
            val svc = Intent(this, MyVpnService::class.java).apply {
                action = MyVpnService.ACTION_START
            }
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    startForegroundService(svc)
                } else {
                    startService(svc)
                }
                app?.recordStartAttempt()
                Log.i(TAG, "BootJobService: VPN service started")
            } catch (e: Throwable) {
                Log.e(TAG, "BootJobService: start service failed", e)
                NotificationErrorLogger.log(this, "BootJobService/startService", e)
                // ✅ جدولة Alarm كشبكة أمان
                try {
                    ServiceRestartReceiver.scheduleAlarm(this, 5)
                } catch (_: Throwable) {}
            }
        } catch (e: Throwable) {
            Log.e(TAG, "BootJobService.onStartJob crashed", e)
            NotificationErrorLogger.log(this, "BootJobService/onStartJob", e)
        }

        jobFinished(params, false)
        return false
    }

    override fun onStopJob(params: JobParameters?): Boolean {
        Log.w(TAG, "BootJobService.onStopJob — will be rescheduled")
        // ✅ true = إعادة الجدولة تلقائياً
        return true
    }
}
