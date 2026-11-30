package gamalsolutions.syria.syrgovervpn

import android.app.Notification
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.app.NotificationCompat

/**
 * مساعد بناء إشعارات VPN.
 * يُستخدم من أي مكان يحتاج إشعار VPN (حالياً MyVpnService يبني إشعاره بنفسه،
 * لكن هذا الملف متاح لأي استخدام مستقبلي).
 */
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
            .setSmallIcon(android.R.drawable.ic_lock_lock)   // ✅ مورد متاح
            .setOngoing(true)
            .setShowWhen(false)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setContentIntent(pi)
            .addAction(
                android.R.drawable.ic_menu_close_clear_cancel,
                "Stop",
                stopPi
            )
            .build()
    }
}
