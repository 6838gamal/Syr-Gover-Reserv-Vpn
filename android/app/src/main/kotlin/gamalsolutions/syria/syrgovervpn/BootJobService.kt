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
 * JobService يفحص دورياً إن كانت خدمة VPN تعمل، ويعيد تشغيلها إن لم تكن.
 *
 * ✅ تم الإصلاح:
 *  - استخدام setMinimumLatency بدلاً من setPeriodic + setOverrideDeadline
 *    (لأن النظام يمنع الجمع بينهما ويُطلق IllegalArgumentException)
 *  - إعادة الجدولة الذاتية في نهاية onStartJob لضمان التكرار كل 15 دقيقة
 *
 * يُفعّل من:
 *  - MyVpnApp.ensureWatchdogScheduled()
 *  - BackgroundBootstrap.scheduleJobWatchdog() في Dart
 */
class BootJobService : JobService() {

    companion object {
        private const val TAG = "VPN_TAG"
        const val JOB_ID = 3001

        // ✅ الحد الأدنى المسموح من JobScheduler
        private const val PERIOD_MS = 15 * 60 * 1000L          // 15 دقيقة

        /**
         * جدولة المراقب (one-shot مع latency).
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

                // لا تعيد الجدولة إذا كان موجوداً
                val pending = js.allPendingJobs?.any { it.id == JOB_ID } == true
                if (pending) {
                    Log.d(TAG, "BootJobService: already scheduled")
                    return
                }

                val component = ComponentName(appContext, BootJobService::class.java)

                // ✅ one-shot مع minimumLatency (لا setPeriodic ولا setOverrideDeadline)
                val info = JobInfo.Builder(JOB_ID, component)
                    .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                    .setPersisted(true)
                    .setMinimumLatency(PERIOD_MS)
                    .build()

                val result = js.schedule(info)
                Log.d(TAG, "BootJobService.schedule result=$result")
                try { VpnLogger.log(TAG, "BootJobService.schedule result=$result") } catch (_: Throwable) {}
            } catch (e: Throwable) {
                Log.e(TAG, "BootJobService.schedule failed", e)
                try { VpnLogger.error(TAG, "BootJobService.schedule failed", e) } catch (_: Throwable) {}
                NotificationErrorLogger.log(context, "BootJobService/schedule", e)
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
         * ✅ one-shot بدون periodic — آمن.
         */
        fun scheduleNow(context: Context) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.LOLLIPOP) return
            try {
                val appContext = context.applicationContext
                val js = appContext.getSystemService(Context.JOB_SCHEDULER_SERVICE) as JobScheduler
                js.cancel(JOB_ID)

                val component = ComponentName(appContext, BootJobService::class.java)
                val info = JobInfo.Builder(JOB_ID, component)
                    .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                    .setMinimumLatency(5_000L)   // ~5 ثوانٍ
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
        try { VpnLogger.log(TAG, "BootJobService.onStartJob") } catch (_: Throwable) {}

        try {
            val app = applicationContext as? MyVpnApp

            // فحص auto_start
            if (app?.isAutoStartEnabled() != true) {
                Log.i(TAG, "BootJobService: auto_start disabled — skip")
                rescheduleNextCycle()
                jobFinished(params, false)
                return false
            }

            // الخدمة تعمل بالفعل؟ لا داعي
            if (MyVpnService.isRunning) {
                Log.i(TAG, "BootJobService: VPN already running — skip")
                rescheduleNextCycle()
                jobFinished(params, false)
                return false
            }

            // إعدادات محفوظة؟
            val hasConfig = try {
                ConfigPersistence.loadLastConfig(this) != null
            } catch (_: Throwable) { false }
            if (!hasConfig) {
                Log.i(TAG, "BootJobService: no saved config — skip")
                rescheduleNextCycle()
                jobFinished(params, false)
                return false
            }

            // صلاحية VPN؟
            if (android.net.VpnService.prepare(this) != null) {
                Log.w(TAG, "BootJobService: VPN permission missing — skip")
                NotificationErrorLogger.log(
                    this, "BootJobService/noVpnPermission", null,
                    "prepare() returned non-null"
                )
                rescheduleNextCycle()
                jobFinished(params, false)
                return false
            }

            // شغّل الخدمة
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
                try {
                    ServiceRestartReceiver.scheduleAlarm(this, 5)
                } catch (_: Throwable) {}
            }
        } catch (e: Throwable) {
            Log.e(TAG, "BootJobService.onStartJob crashed", e)
            NotificationErrorLogger.log(this, "BootJobService/onStartJob", e)
        }

        // ✅ إعادة جدولة للدورة القادمة (one-shot لا يتكرر تلقائياً)
        rescheduleNextCycle()
        jobFinished(params, false)
        return false
    }

    override fun onStopJob(params: JobParameters?): Boolean {
        Log.w(TAG, "BootJobService.onStopJob — will be rescheduled")
        return true
    }

    /**
     * ✅ إعادة جدولة للدورة القادمة.
     * ملاحظة: نستخدم js.cancel ثم js.schedule مباشرةً لأن schedule()
     * العادية ترى المهمة الحالية pending أثناء التنفيذ.
     */
    private fun rescheduleNextCycle() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.LOLLIPOP) return
        try {
            val js = getSystemService(Context.JOB_SCHEDULER_SERVICE) as JobScheduler
            js.cancel(JOB_ID)

            val component = ComponentName(this, BootJobService::class.java)
            val info = JobInfo.Builder(JOB_ID, component)
                .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                .setPersisted(true)
                .setMinimumLatency(PERIOD_MS)
                .build()
            js.schedule(info)
            Log.d(TAG, "BootJobService: rescheduled next cycle OK")
            try { VpnLogger.log(TAG, "BootJobService: rescheduled next cycle OK") } catch (_: Throwable) {}
        } catch (e: Throwable) {
            Log.e(TAG, "BootJobService: reschedule failed", e)
            try { VpnLogger.error(TAG, "BootJobService: reschedule failed", e) } catch (_: Throwable) {}
        }
    }
}
