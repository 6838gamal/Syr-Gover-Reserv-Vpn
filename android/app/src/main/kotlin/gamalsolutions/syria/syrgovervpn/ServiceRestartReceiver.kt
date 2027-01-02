package gamalsolutions.syria.syrgovervpn

import android.app.AlarmManager
import android.app.PendingIntent
import android.app.job.JobInfo
import android.app.job.JobScheduler
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Build
import android.util.Log

class ServiceRestartReceiver : BroadcastReceiver() {

    companion object {
        private const val TAG = "VPN_TAG"
        const val ACTION = "gamalsolutions.syria.syrgovervpn.ACTION_RESTART_VPN"
        private const val REQ_CODE = 2001
        private const val JOB_ID = 2002

        fun scheduleAlarm(context: Context, minutes: Int) {
            val appContext = context.applicationContext
            val am = appContext.getSystemService(Context.ALARM_SERVICE) as AlarmManager
            val pi = pendingIntent(appContext)

            val delayMs = if (minutes <= 0) 1_000L else minutes * 60_000L
            val triggerAt = System.currentTimeMillis() + delayMs

            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    if (am.canScheduleExactAlarms()) {
                        am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, pi)
                        Log.d(TAG, "Restart alarm (exact) in ${delayMs}ms")
                    } else {
                        am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, pi)
                        Log.d(TAG, "Restart alarm (inexact) in ${delayMs}ms")
                    }
                } else {
                    am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, pi)
                    Log.d(TAG, "Restart alarm (exact) in ${delayMs}ms")
                }
            } catch (e: Throwable) {
                Log.e(TAG, "scheduleAlarm failed", e)
                NotificationErrorLogger.log(appContext, "ServiceRestartReceiver/scheduleAlarm", e)
            }
        }

        fun scheduleJob(context: Context, delayMs: Long = 5_000L) {
            val appContext = context.applicationContext
            val js = appContext.getSystemService(Context.JOB_SCHEDULER_SERVICE) as JobScheduler
            val component = ComponentName(appContext, RestartJobService::class.java)

            val minLatency = delayMs.coerceAtLeast(1_000L)
            val overrideDeadline = minLatency + 10_000L

            val job = JobInfo.Builder(JOB_ID, component)
                .setMinimumLatency(minLatency)
                .setOverrideDeadline(overrideDeadline)
                .setPersisted(true)
                .build()

            try {
                val result = js.schedule(job)
                Log.d(TAG, "scheduleJob result=$result delayMs=$delayMs")
                if (result != JobScheduler.RESULT_SUCCESS) {
                    NotificationErrorLogger.log(
                        appContext, "ServiceRestartReceiver/scheduleJob", null,
                        "js.schedule returned $result"
                    )
                }
            } catch (e: Throwable) {
                Log.e(TAG, "scheduleJob failed", e)
                NotificationErrorLogger.log(appContext, "ServiceRestartReceiver/scheduleJob", e)
            }
        }

        fun cancelAlarm(context: Context) {
            val appContext = context.applicationContext
            try {
                val am = appContext.getSystemService(Context.ALARM_SERVICE) as AlarmManager
                am.cancel(pendingIntent(appContext))
                val js = appContext.getSystemService(Context.JOB_SCHEDULER_SERVICE) as JobScheduler
                js.cancel(JOB_ID)
                Log.d(TAG, "Restart alarm+job cancelled")
            } catch (e: Throwable) {
                Log.w(TAG, "cancelAlarm failed", e)
            }
        }

        private fun pendingIntent(context: Context): PendingIntent {
            val intent = Intent(context, ServiceRestartReceiver::class.java).apply {
                action = ACTION
            }
            return PendingIntent.getBroadcast(
                context, REQ_CODE, intent,
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
        }
    }

    override fun onReceive(context: Context, intent: Intent) {
        Log.i(TAG, "ServiceRestartReceiver fired: action=${intent.action}")

        val appContext = context.applicationContext
        val app = appContext as? MyVpnApp

        val hasConfig = try {
            ConfigPersistence.loadLastConfig(appContext) != null ||
                ConfigPersistence.loadSelectedConfig(appContext) != null
        } catch (e: Throwable) {
            Log.w(TAG, "loadConfig failed", e)
            false
        }

        val wasConnected = try {
            MyVpnService.getInstance() != null
        } catch (_: Throwable) { false }

        // ✅ Logs إضافية قبل القرار
        val autoStart = app?.isAutoStartEnabled()
        Log.i(
            TAG,
            "ServiceRestartReceiver: hasConfig=$hasConfig wasConnected=$wasConnected " +
                "autoStart=$autoStart isRunning=${MyVpnService.isRunning} " +
                "instance=${MyVpnService.getInstance() != null}"
        )

        val shouldRestart = hasConfig && (wasConnected || autoStart == true)

        if (!shouldRestart) {
            Log.i(
                TAG,
                "skip restart: hasConfig=$hasConfig wasConnected=$wasConnected " +
                    "autoStart=$autoStart"
            )
            return
        }

        if (android.net.VpnService.prepare(appContext) != null) {
            Log.w(TAG, "VPN permission missing — skip")
            NotificationErrorLogger.log(
                appContext, "ServiceRestartReceiver/noVpnPermission", null,
                "prepare() returned non-null"
            )
            return
        }

        Log.i(
            TAG,
            "dispatching ACTION_START (idempotent) — " +
                "isRunning=${MyVpnService.isRunning} " +
                "instance=${MyVpnService.getInstance() != null}"
        )

        val svc = Intent(appContext, MyVpnService::class.java).apply {
            action = MyVpnService.ACTION_START
        }
        val started = try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                appContext.startForegroundService(svc)
            } else {
                appContext.startService(svc)
            }
            app?.recordStartAttempt()
            Log.i(TAG, "VPN service start dispatched")
            true
        } catch (e: Throwable) {
            Log.e(TAG, "start failed: ${e.javaClass.simpleName}: ${e.message}", e)
            NotificationErrorLogger.log(appContext, "ServiceRestartReceiver/start", e)
            false
        }

        if (!started) {
            try {
                scheduleJob(appContext, 5_000L)
                Log.i(TAG, "Rescheduled via JobScheduler in 5s")
            } catch (_: Throwable) {
                try { scheduleAlarm(appContext, 5) } catch (_: Throwable) {}
            }
        }
    }
}
