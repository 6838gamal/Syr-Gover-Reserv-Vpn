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
import com.wireguard.android.backend.Tunnel

/**
 * JobService يفحص دورياً إن كانت خدمة VPN تعمل، ويعيد تشغيلها إن لم تكن.
 *
 * ✅ الإصلاحات:
 *  - setMinimumLatency + setOverrideDeadline (one-shot) بدلاً من setPeriodic
 *  - إعادة الجدولة الذاتية في نهاية onStartJob
 *  - fallback إلى AlarmManager إذا فشل js.schedule
 *  - التحقق من currentTunnelState == UP (وليس isRunning فقط)
 *  - التحقق من lastStopReason (عدم إعادة التشغيل بعد إيقاف يدوي)
 *  - معالجة ForegroundServiceStartNotAllowedException
 *  - recordStartAttempt قبل startForegroundService
 *  - scheduleAlarm بالميلي ثانية (5_000L)
 */
class BootJobService : JobService() {

    companion object {
        private const val TAG = "VPN_TAG"
        const val JOB_ID = 3001

        // ✅ الحد الأدنى المسموح من JobScheduler
        private const val PERIOD_MS = 15 * 60 * 1000L          // 15 دقيقة
        private const val OVERRIDE_DEADLINE_MS = 20 * 60 * 1000L // 20 دقيقة

        /**
         * جدولة المراقب (one-shot مع latency + deadline).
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

                // ✅ one-shot مع minimumLatency + overrideDeadline
                val info = JobInfo.Builder(JOB_ID, component)
                    .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                    .setPersisted(true)
                    .setMinimumLatency(PERIOD_MS)
                    .setOverrideDeadline(OVERRIDE_DEADLINE_MS)
                    .build()

                val result = js.schedule(info)
                Log.d(TAG, "BootJobService.schedule result=$result")
                try { VpnLogger.log(TAG, "BootJobService.schedule result=$result") } catch (_: Throwable) {}

                if (result != JobScheduler.RESULT_SUCCESS) {
                    Log.w(TAG, "BootJobService.schedule failed — falling back to alarm")
                    try {
                        ServiceRestartReceiver.scheduleAlarm(appContext, PERIOD_MS)
                    } catch (_: Throwable) {}
                }
            } catch (e: Throwable) {
                Log.e(TAG, "BootJobService.schedule failed", e)
                try { VpnLogger.error(TAG, "BootJobService.schedule failed", e) } catch (_: Throwable) {}
                NotificationErrorLogger.log(context, "BootJobService/schedule", e)
                // ✅ fallback: جدولة alarm
                try {
                    ServiceRestartReceiver.scheduleAlarm(context, PERIOD_MS)
                } catch (_: Throwable) {}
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
         */
        fun scheduleNow(context: Context) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.LOLLIPOP) return

            // ✅ تحقق من auto_start
            val app = context.applicationContext as? MyVpnApp
            if (app?.isAutoStartEnabled() != true) {
                Log.d(TAG, "BootJobService.scheduleNow: auto_start disabled — skip")
                return
            }

            try {
                val appContext = context.applicationContext
                val js = appContext.getSystemService(Context.JOB_SCHEDULER_SERVICE) as JobScheduler
                js.cancel(JOB_ID)

                val component = ComponentName(appContext, BootJobService::class.java)
                val info = JobInfo.Builder(JOB_ID, component)
                    .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                    .setMinimumLatency(5_000L)   // ~5 ثوانٍ
                    .build()

                val result = js.schedule(info)
                Log.d(TAG, "BootJobService.scheduleNow: result=$result")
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

            // 1. فحص auto_start
            if (app?.isAutoStartEnabled() != true) {
                Log.i(TAG, "BootJobService: auto_start disabled — skip")
                rescheduleNextCycle()
                if (params != null) jobFinished(params, false)
                return false
            }

            // 2. ✅ فحص آخر سبب إيقاف (عدم إعادة التشغيل بعد إيقاف يدوي)
            val lastStopReason = app.getLastStopReason()
            val wasManualStop = lastStopReason == "manual_stop" || lastStopReason == "revoked"
            if (wasManualStop) {
                Log.i(TAG, "BootJobService: manual stop ($lastStopReason) — skip")
                rescheduleNextCycle()
                if (params != null) jobFinished(params, false)
                return false
            }

            // 3. ✅ الخدمة تعمل والنفق UP؟ لا داعي
            val isVpnActuallyUp = try {
                MyVpnService.isRunning && MyVpnService.currentTunnelState == Tunnel.State.UP
            } catch (_: Throwable) { false }

            if (isVpnActuallyUp) {
                Log.i(TAG, "BootJobService: VPN already UP — skip")
                rescheduleNextCycle()
                if (params != null) jobFinished(params, false)
                return false
            }

            // 4. إعدادات محفوظة؟
            val hasConfig = try {
                ConfigPersistence.loadLastConfig(this) != null
            } catch (_: Throwable) { false }
            if (!hasConfig) {
                Log.i(TAG, "BootJobService: no saved config — skip")
                rescheduleNextCycle()
                if (params != null) jobFinished(params, false)
                return false
            }

            // 5. صلاحية VPN؟
            if (android.net.VpnService.prepare(this) != null) {
                Log.w(TAG, "BootJobService: VPN permission missing — skip")
                NotificationErrorLogger.log(
                    this, "BootJobService/noVpnPermission", null,
                    "prepare() returned non-null"
                )
                rescheduleNextCycle()
                if (params != null) jobFinished(params, false)
                return false
            }

            // 6. شغّل الخدمة
            val svc = Intent(this, MyVpnService::class.java).apply {
                action = MyVpnService.ACTION_START
            }

            // ✅ سجّل المحاولة قبل startForegroundService
            app.recordStartAttempt()

            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    startForegroundService(svc)
                } else {
                    startService(svc)
                }
                Log.i(TAG, "BootJobService: VPN service started")
            } catch (e: android.app.ForegroundServiceStartNotAllowedException) {
                Log.e(TAG, "BootJobService: startForegroundService not allowed", e)
                NotificationErrorLogger.log(this, "BootJobService/startNotAllowed", e)
                try {
                    ServiceRestartReceiver.scheduleAlarm(this, 5_000L)
                } catch (_: Throwable) {}
            } catch (e: Throwable) {
                Log.e(TAG, "BootJobService: start service failed", e)
                NotificationErrorLogger.log(this, "BootJobService/startService", e)
                try {
                    ServiceRestartReceiver.scheduleAlarm(this, 5_000L)
                } catch (_: Throwable) {}
            }
        } catch (e: Throwable) {
            Log.e(TAG, "BootJobService.onStartJob crashed", e)
            NotificationErrorLogger.log(this, "BootJobService/onStartJob", e)
        }

        // ✅ إعادة جدولة للدورة القادمة
        rescheduleNextCycle()
        if (params != null) {
            jobFinished(params, false)
        }
        return false
    }

    override fun onStopJob(params: JobParameters?): Boolean {
        Log.w(TAG, "BootJobService.onStopJob — will be rescheduled")
        return true
    }

    /**
     * ✅ إعادة جدولة للدورة القادمة مع fallback إلى AlarmManager.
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
                .setOverrideDeadline(OVERRIDE_DEADLINE_MS)
                .build()
            val result = js.schedule(info)
            Log.d(TAG, "BootJobService: rescheduled next cycle result=$result")
            try { VpnLogger.log(TAG, "BootJobService: rescheduled next cycle result=$result") } catch (_: Throwable) {}

            if (result != JobScheduler.RESULT_SUCCESS) {
                Log.w(TAG, "BootJobService: reschedule failed (result=$result) — falling back to alarm")
                try {
                    ServiceRestartReceiver.scheduleAlarm(this, PERIOD_MS)
                } catch (_: Throwable) {}
            }
        } catch (e: Throwable) {
            Log.e(TAG, "BootJobService: reschedule failed", e)
            try { VpnLogger.error(TAG, "BootJobService: reschedule failed", e) } catch (_: Throwable) {}
            try {
                ServiceRestartReceiver.scheduleAlarm(this, PERIOD_MS)
            } catch (_: Throwable) {}
        }
    }
}
