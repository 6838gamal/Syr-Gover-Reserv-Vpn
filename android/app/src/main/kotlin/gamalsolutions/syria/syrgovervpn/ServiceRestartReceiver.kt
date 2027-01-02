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
import com.wireguard.android.backend.Tunnel

class ServiceRestartReceiver : BroadcastReceiver() {

    companion object {
        private const val TAG = "VPN_TAG"
        const val ACTION = "gamalsolutions.syria.syrgovervpn.ACTION_RESTART_VPN"
        private const val REQ_CODE = 2001
        private const val JOB_ID = 2002

        /**
         * ✅ التوقيع: delayMs بالميلي ثانية (وليس دقائق)
         *    هذا يتوافق مع كل الاستدعاءات في MyVpnService و MyVpnApp.
         */
        fun scheduleAlarm(context: Context, delayMs: Long) {
            val appContext = context.applicationContext
            val am = appContext.getSystemService(Context.ALARM_SERVICE) as AlarmManager
            val pi = pendingIntent(appContext)

            val safeDelay = delayMs.coerceAtLeast(1_000L)
            val triggerAt = System.currentTimeMillis() + safeDelay

            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    if (am.canScheduleExactAlarms()) {
                        am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, pi)
                        Log.d(TAG, "Restart alarm (exact) in ${safeDelay}ms")
                    } else {
                        am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, pi)
                        Log.d(TAG, "Restart alarm (inexact) in ${safeDelay}ms")
                    }
                } else {
                    am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, pi)
                    Log.d(TAG, "Restart alarm (exact) in ${safeDelay}ms")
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
            val intent = Intent(context, ServiceRestartReceiver::class.java)
            intent.action = ACTION  // ✅ بدلاً من apply { action = ... }
            return PendingIntent.getBroadcast(
                context, REQ_CODE, intent,
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
        }
    }

    override fun onReceive(context: Context, intent: Intent) {
        val intentAction = intent.action  // ✅ أعد تسمية المتغير المحلي
        Log.i(TAG, "ServiceRestartReceiver fired: action=$intentAction")

        if (intentAction != ACTION) {
            Log.w(TAG, "unexpected action: $intentAction — ignoring")
            return
        }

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
            MyVpnService.isRunning && MyVpnService.currentTunnelState == Tunnel.State.UP
        } catch (_: Throwable) { false }

        val lastStopReason = app?.getLastStopReason()
        val wasManualStop = lastStopReason == "manual_stop" || lastStopReason == "revoked"

        val autoStart = app?.isAutoStartEnabled()

        Log.i(
            TAG,
            "ServiceRestartReceiver: hasConfig=$hasConfig wasConnected=$wasConnected " +
                "autoStart=$autoStart wasManualStop=$wasManualStop " +
                "lastStopReason=$lastStopReason " +
                "isRunning=${MyVpnService.isRunning} " +
                "instance=${MyVpnService.getInstance() != null}"
        )

        // ✅ إذا VPN لا يزال UP، لا تفعل شيئاً (idempotent)
        if (wasConnected) {
            Log.i(TAG, "ServiceRestartReceiver: VPN still UP — skip (idempotent)")
            return
        }

        val shouldRestart = hasConfig && !wasManualStop && (wasConnected || autoStart == true)

        if (!shouldRestart) {
            Log.i(
                TAG,
                "skip restart: hasConfig=$hasConfig wasConnected=$wasConnected " +
                    "autoStart=$autoStart wasManualStop=$wasManualStop"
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

        // ✅ استخدم Intent مباشرة بدلاً من apply
        val svc = Intent(appContext, MyVpnService::class.java)
        svc.action = MyVpnService.ACTION_START

        // ✅ سجّل المحاولة قبل startForegroundService
        app?.recordStartAttempt()

        val started = try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                appContext.startForegroundService(svc)
            } else {
                appContext.startService(svc)
            }
            Log.i(TAG, "VPN service start dispatched")
            true
        } catch (e: android.app.ForegroundServiceStartNotAllowedException) {
            Log.e(TAG, "startForegroundService not allowed from background", e)
            NotificationErrorLogger.log(
                appContext, "ServiceRestartReceiver/startNotAllowed", e
            )
            false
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
                try { scheduleAlarm(appContext, 5_000L) } catch (_: Throwable) {}
            }
        }
    }
}
