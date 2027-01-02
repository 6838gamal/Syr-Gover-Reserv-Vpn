package gamalsolutions.syria.syrgovervpn

import android.app.job.JobParameters
import android.app.job.JobService
import android.content.Intent
import android.os.Build
import android.util.Log

/**
 * JobService لإعادة تشغيل خدمة VPN.
 * JobScheduler يسمح ببدء الخدمات الأمامية حتى من الخلفية
 * (استثناء صريح من قيود Android 12+).
 *
 * ✅ الإصلاحات:
 *  - التحقق من lastStopReason (عدم إعادة التشغيل بعد إيقاف يدوي)
 *  - معالجة ForegroundServiceStartNotAllowedException
 *  - recordStartAttempt قبل startForegroundService
 *  - jobFinished(params, true) عند الفشل
 *  - fallback إلى AlarmManager عند فشل startForegroundService
 *  - التحقق من params != null قبل jobFinished
 */
class RestartJobService : JobService() {

    private val TAG = "VPN_TAG"

    override fun onStartJob(params: JobParameters?): Boolean {
        Log.i(TAG, "RestartJobService.onStartJob")
        try { VpnLogger.log(TAG, "RestartJobService.onStartJob") } catch (_: Throwable) {}

        val app = application as? MyVpnApp

        // 1. فحص الإعدادات المحفوظة
        val hasConfig = try {
            ConfigPersistence.loadLastConfig(this) != null ||
                ConfigPersistence.loadSelectedConfig(this) != null
        } catch (_: Throwable) { false }

        // 2. ✅ فحص آخر سبب إيقاف (عدم إعادة التشغيل بعد إيقاف يدوي)
        val lastStopReason = app?.getLastStopReason()
        val wasManualStop = lastStopReason == "manual_stop" || lastStopReason == "revoked"

        // 3. فحص auto_start
        val autoStart = app?.isAutoStartEnabled() == true

        val shouldRestart = hasConfig && !wasManualStop && autoStart
        if (!shouldRestart) {
            Log.i(
                TAG,
                "RestartJobService: skip — hasConfig=$hasConfig " +
                    "wasManualStop=$wasManualStop autoStart=$autoStart " +
                    "lastStopReason=$lastStopReason"
            )
            if (params != null) {
                jobFinished(params, false)
            }
            return false
        }

        // 4. فحص صلاحية VPN
        if (android.net.VpnService.prepare(this) != null) {
            Log.w(TAG, "RestartJobService: skip — VPN permission missing")
            NotificationErrorLogger.log(
                this, "RestartJobService/noVpnPermission", null,
                "prepare() returned non-null"
            )
            if (params != null) {
                jobFinished(params, false)
            }
            return false
        }

        // 5. إرسال ACTION_START (idempotent — لا نثق بـ isRunning)
        Log.i(
            TAG,
            "RestartJobService: isRunning=${MyVpnService.isRunning} " +
                "instance=${MyVpnService.getInstance() != null} — dispatching ACTION_START"
        )

        val svc = Intent(this, MyVpnService::class.java).apply {
            action = MyVpnService.ACTION_START
        }

        // ✅ سجّل المحاولة قبل startForegroundService
        app?.recordStartAttempt()

        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                startForegroundService(svc)
            } else {
                startService(svc)
            }
            Log.i(TAG, "RestartJobService: service started")
            if (params != null) {
                jobFinished(params, false)
            }
            false
        } catch (e: android.app.ForegroundServiceStartNotAllowedException) {
            Log.e(TAG, "RestartJobService: startForegroundService not allowed", e)
            NotificationErrorLogger.log(this, "RestartJobService/startNotAllowed", e)
            // ✅ fallback: جدولة alarm
            try {
                ServiceRestartReceiver.scheduleAlarm(this, 5_000L)
            } catch (_: Throwable) {}
            if (params != null) {
                jobFinished(params, true)  // ✅ أعد الجدولة
            }
            true
        } catch (e: Throwable) {
            Log.e(TAG, "RestartJobService: start failed", e)
            NotificationErrorLogger.log(this, "RestartJobService/start", e)
            // ✅ fallback: جدولة alarm
            try {
                ServiceRestartReceiver.scheduleAlarm(this, 5_000L)
            } catch (_: Throwable) {}
            if (params != null) {
                jobFinished(params, true)  // ✅ أعد الجدولة
            }
            true
        }
    }

    override fun onStopJob(params: JobParameters?): Boolean {
        Log.w(TAG, "RestartJobService.onStopJob — will be rescheduled")
        try { VpnLogger.log(TAG, "RestartJobService.onStopJob") } catch (_: Throwable) {}
        return true  // أعد الجدولة
    }
}
