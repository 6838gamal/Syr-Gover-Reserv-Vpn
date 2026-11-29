package gamalsolutions.syria.syrgovervpn

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.PersistableBundle
import android.util.Log

/**
 * JobService يفحص كل ~15 دقيقة إن كانت خدمة VPN تعمل،
 * ويعيد تشغيلها إن لم تكن.
 * يعمل حتى مع Doze (لأنه JobScheduler).
 */
class BootJobService : JobService() {

    companion object {
        const val JOB_ID = 3001

        fun schedule(context: Context) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.LOLLIPOP) return
            val js = context.getSystemService(Context.JOB_SCHEDULER_SERVICE) as JobScheduler
            val component = ComponentName(context, BootJobService::class.java)

            val info = JobInfo.Builder(JOB_ID, component)
                .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                .setPersisted(true)                    // يبقى بعد الإقلاع
                .setPeriodic(15 * 60 * 1000L)          // كل 15 دقيقة (الحد الأدنى)
                .setOverrideDeadline(20 * 60 * 1000L)
                .build()

            js.schedule(info)
            Log.d("BootJobService", "job scheduled")
        }

        fun cancel(context: Context) {
            val js = context.getSystemService(Context.JOB_SCHEDULER_SERVICE) as JobScheduler
            js.cancel(JOB_ID)
        }
    }

    override fun onStartJob(params: JobParameters?): Boolean {
        Log.d("BootJobService", "onStartJob")
        if (!getSharedPreferences("vpn_prefs", MODE_PRIVATE)
                .getBoolean("auto_start", true)) {
            return false
        }
        if (!MyVpnService.isRunning) {
            val svc = Intent(this, MyVpnService::class.java).apply {
                action = MyVpnService.ACTION_START
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                startForegroundService(svc)
            } else {
                startService(svc)
            }
        }
        jobFinished(params, false)
        return false
    }

    override fun onStopJob(params: JobParameters?): Boolean = true
}
