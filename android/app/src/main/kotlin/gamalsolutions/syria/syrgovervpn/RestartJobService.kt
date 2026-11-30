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
    override fun onStartJob(params: JobParameters?): Boolean {
        Log.i("VPN_TAG", "RestartJobService.onStartJob")

        val app = application as? MyVpnApp
        if (app?.isAutoStartEnabled() != true) {
            jobFinished(params, false); return false
        }

        val hasConfig = try {
            ConfigPersistence.loadLastConfig(this) != null
        } catch (_: Throwable) { false }
        if (!hasConfig) { jobFinished(params, false); return false }

        if (android.net.VpnService.prepare(this) != null) {
            jobFinished(params, false); return false
        }

        if (MyVpnService.isRunning) { jobFinished(params, false); return false }

        val svc = Intent(this, MyVpnService::class.java).apply {
            action = MyVpnService.ACTION_START
        }
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                startForegroundService(svc)
            } else {
                startService(svc)
            }
            Log.i("VPN_TAG", "RestartJobService: service started")
            jobFinished(params, false)
            false
        } catch (e: Throwable) {
            Log.e("VPN_TAG", "RestartJobService: start failed", e)
            NotificationErrorLogger.log(this, "RestartJobService/start", e)
            true  // reschedule
        }
    }

    override fun onStopJob(params: JobParameters?): Boolean {
        Log.w("VPN_TAG", "RestartJobService.onStopJob")
        return true  // أعد الجدولة
    }
}
