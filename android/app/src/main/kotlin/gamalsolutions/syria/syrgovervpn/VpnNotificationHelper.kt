package gamalsolutions.syria.syrgovervpn

import android.app.Notification
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat

object VpnNotificationHelper {

    const val CHANNEL_ID = "vpn_connection"
    const val MAINT_CHANNEL_ID = "vpn_maintenance"
    const val NOTIF_ID = 1001

    fun buildVpnNotification(context: Context): Notification {
        // اضغط على الإشعار → يفتح التطبيق
        val launch = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pi = PendingIntent.getActivity(
            context, 0, launch,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        // زر إيقاف
        val stopIntent = Intent(context, MyVpnService::class.java).apply {
            action = MyVpnService.ACTION_STOP
        }
        val stopPi = PendingIntent.getService(
            context, 1, stopIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        return NotificationCompat.Builder(context, CHANNEL_ID)
            .setContentTitle("VPN is active")
            .setContentText("Your connection is secured")
            .setSmallIcon(android.R.drawable.stat_sys_vpn_ic)
            .setOngoing(true)                 // لا يمكن إزالته
            .setShowWhen(false)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setContentIntent(pi)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Stop", stopPi)
            .build()
    }
}
