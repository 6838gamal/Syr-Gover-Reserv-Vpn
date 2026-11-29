package gamalsolutions.syria.syrgovervpn

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.util.Log

class ServiceRestartReceiver : BroadcastReceiver() {

    companion object {
        const val ACTION = "com.your.vpn.ACTION_RESTART_VPN"
        private const val REQ_CODE = 2001

        /**
         * جدولة إعادة تشغيل احتياطية بعد [minutes] دقيقة.
         * - تستخدم setExactAndAllowWhileIdle لتجاوز Doze.
         * - إذا لم تكن SCHEDULE_EXACT_ALARM ممنوحة، تستخدم setAndAllowWhileIdle.
         */
        fun scheduleAlarm(context: Context, minutes: Int) {
            val am = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
            val pi = pendingIntent(context)
            val triggerAt = System.currentTimeMillis() + minutes * 60_000L

            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                    am.canScheduleExactAlarms()) {
                    am.setExactAndAllowWhileIdle(
                        AlarmManager.RTC_WAKEUP, triggerAt, pi
                    )
                } else {
                    am.setAndAllowWhileIdle(
                        AlarmManager.RTC_WAKEUP, triggerAt, pi
                    )
                }
                Log.d("RestartReceiver", "Alarm scheduled in $minutes min")
            } catch (e: SecurityException) {
                Log.e("RestartReceiver", "Alarm permission denied", e)
            }
        }

        fun cancelAlarm(context: Context) {
            val am = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
            am.cancel(pendingIntent(context))
        }

        private fun pendingIntent(context: Context): PendingIntent {
            val intent = Intent(context, ServiceRestartReceiver::class.java)
                .setAction(ACTION)
            return PendingIntent.getBroadcast(
                context,
                REQ_CODE,
                intent,
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
        }
    }

    override fun onReceive(context: Context, intent: Intent) {
        Log.d("RestartReceiver", "onReceive — restarting VPN")
        if (!context.getSharedPreferences("vpn_prefs", Context.MODE_PRIVATE)
                .getBoolean("auto_start", true)) return

        val svc = Intent(context, MyVpnService::class.java).apply {
            action = MyVpnService.ACTION_START
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            context.startForegroundService(svc)
        } else {
            context.startService(svc)
        }
    }
}
