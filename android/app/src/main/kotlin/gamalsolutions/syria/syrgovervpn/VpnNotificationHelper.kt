package gamalsolutions.syria.syrgovervpn

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.app.NotificationCompat

/**
 * مساعد بناء إشعارات VPN.
 * يُستخدم من أي مكان يحتاج إشعار VPN (حالياً MyVpnService يبني إشعاره بنفسه،
 * لكن هذا الملف متاح لأي استخدام مستقبلي).
 *
 * ✅ الإصلاحات:
 *  - CHANNEL_ID = "vpn_channel_v2" (موحّد مع MyVpnService)
 *  - NOTIF_ID = 1001 (موحّد مع MyVpnService.NOTIF_ID)
 *  - ensureChannel() لضمان وجود القناة قبل البناء
 *  - R.drawable.ic_notification بدلاً من android.R.drawable.ic_lock_lock
 */
object VpnNotificationHelper {

    // ✅ موحّد مع MyVpnService.CHANNEL_ID
    const val CHANNEL_ID = "vpn_channel_v2"
    const val MAINT_CHANNEL_ID = "vpn_maintenance"
    // ✅ موحّد مع MyVpnService.NOTIF_ID
    const val NOTIF_ID = 1001

    /**
     * ✅ ينشئ القناة إذا لم تكن موجودة (لضمان ظهور الإشعار على API 26+)
     */
    private fun ensureChannel(context: Context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            if (nm.getNotificationChannel(CHANNEL_ID) == null) {
                val ch = NotificationChannel(
                    CHANNEL_ID,
                    "VPN Connection",
                    NotificationManager.IMPORTANCE_LOW
                ).apply {
                    description = "Persistent notification while VPN is active"
                    setShowBadge(false)
                    enableLights(false)
                    enableVibration(false)
                    setSound(null, null)
                    lockscreenVisibility = Notification.VISIBILITY_PUBLIC
                }
                nm.createNotificationChannel(ch)
            }
        }
    }

    fun buildVpnNotification(context: Context): Notification {
        // ✅ تأكد من وجود القناة
        ensureChannel(context)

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
            .setSmallIcon(R.drawable.ic_notification)  // ✅ أيقونة التطبيق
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
