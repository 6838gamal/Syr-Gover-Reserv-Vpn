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
 */
class RestartJobService : JobService() {

    private val TAG = "VPN_TAG"

    override fun onStartJob(params: JobParameters?): Boolean {
        Log.i(TAG, "RestartJobService.onStartJob")

        val app = application as? MyVpnApp

        val hasConfig = try {
            ConfigPersistence.loadLastConfig(this) != null ||
                ConfigPersistence.loadSelectedConfig(this) != null
        } catch (_: Throwable) { false }

        val shouldRestart = hasConfig && (app?.isAutoStartEnabled() == true)
        if (!shouldRestart) {
            Log.i(TAG, "RestartJobService: skip — hasConfig=$hasConfig autoStart=${app?.isAutoStartEnabled()}")
            jobFinished(params, false)
            return false
        }

        if (android.net.VpnService.prepare(this) != null) {
            Log.w(TAG, "RestartJobService: skip — VPN permission missing")
            jobFinished(params, false)
            return false
        }

        // ✅ لا تثق بـ isRunning (stale بعد SIGKILL).
        //    أرسل ACTION_START دائمًا — idempotent.
        Log.i(
            TAG,
            "RestartJobService: isRunning=${MyVpnService.isRunning} " +
                "instance=${MyVpnService.getInstance() != null} — dispatching ACTION_START"
        )

        val svc = Intent(this, MyVpnService::class.java).apply {
            action = MyVpnService.ACTION_START
        }

        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                startForegroundService(svc)
            } else {
                startService(svc)
            }
            Log.i(TAG, "RestartJobService: service started")
            jobFinished(params, false)
            false
        } catch (e: Throwable) {
            Log.e(TAG, "RestartJobService: start failed", e)
            NotificationErrorLogger.log(this, "RestartJobService/start", e)
            true  // reschedule
        }
    }

    override fun onStopJob(params: JobParameters?): Boolean {
        Log.w(TAG, "RestartJobService.onStopJob")
        return true  // أعد الجدولة
    }
}
