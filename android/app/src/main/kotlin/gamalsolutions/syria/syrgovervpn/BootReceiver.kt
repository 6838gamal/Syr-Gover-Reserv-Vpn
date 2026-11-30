package gamalsolutions.syria.syrgovervpn

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.VpnService
import android.os.Build
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat

class BootReceiver : BroadcastReceiver() {

    companion object {
        private const val TAG = "VPN_TAG"
        private const val AUTOSTART_CHANNEL_ID = "autostart_channel"
        private const val AUTOSTART_NOTIF_ID = 2001

        // ✅ تأخير بعد الإقلاع لضمان استقرار النظام
        private const val BOOT_STARTUP_DELAY_MS = 5_000L
    }

    override fun onReceive(context: Context, intent: Intent) {
        Log.i(TAG, "BootReceiver received: ${intent.action}")
        VpnLogger.log(TAG, "BootReceiver received: action=${intent.action}")   // ✅ NEW

        when (intent.action) {
            Intent.ACTION_BOOT_COMPLETED,
            "android.intent.action.LOCKED_BOOT_COMPLETED",
            Intent.ACTION_MY_PACKAGE_REPLACED,
            "android.intent.action.QUICKBOOT_POWERON",
            "com.htc.intent.action.QUICKBOOT_POWERON" -> handleAutostart(context, intent)

            else -> {
                Log.d(TAG, "BootReceiver: ignored action ${intent.action}")
                VpnLogger.log(TAG, "BootReceiver: ignored action ${intent.action}")   // ✅ NEW
            }
        }
    }

    private fun handleAutostart(context: Context, intent: Intent) {
        // ✅ goAsync لتفادي ANR إذا أضفنا تأخيراً
        val pendingResult = goAsync()
        val appContext = context.applicationContext

        Thread {
            try {
                doHandleAutostart(appContext, intent)
            } catch (e: Throwable) {
                Log.e(TAG, "handleAutostart crashed", e)
                VpnLogger.error(TAG, "BootReceiver/outer crashed", e)   // ✅ NEW
                NotificationErrorLogger.log(appContext, "BootReceiver/outer", e)
            } finally {
                try { pendingResult.finish() } catch (_: Throwable) {}
            }
        }.start()
    }

    private fun doHandleAutostart(context: Context, intent: Intent) {
        VpnLogger.log(TAG, "BootReceiver: doHandleAutostart started for action=${intent.action}")   // ✅ NEW

        // 0) تأخير بعد BOOT_COMPLETED (وليس بعد MY_PACKAGE_REPLACED)
        if (intent.action == Intent.ACTION_BOOT_COMPLETED ||
            intent.action == "android.intent.action.LOCKED_BOOT_COMPLETED" ||
            intent.action == "android.intent.action.QUICKBOOT_POWERON" ||
            intent.action == "com.htc.intent.action.QUICKBOOT_POWERON") {
            Log.d(TAG, "BootReceiver: delaying ${BOOT_STARTUP_DELAY_MS}ms for system stability")
            VpnLogger.log(TAG, "BootReceiver: delaying ${BOOT_STARTUP_DELAY_MS}ms for system stability")   // ✅ NEW
            try { Thread.sleep(BOOT_STARTUP_DELAY_MS) } catch (_: InterruptedException) {}
        }

        // 1) VPN نشط بالفعل؟
        val currentState = try {
            VpnStateBus.snapshot()["state"] as? String
        } catch (e: Throwable) {
            Log.w(TAG, "VpnStateBus.snapshot failed: ${e.message}")
            VpnLogger.error(TAG, "BootReceiver: VpnStateBus.snapshot failed", e)   // ✅ NEW
            null
        }
        if (currentState == "connected" || currentState == "connecting") {
            Log.i(TAG, "VPN state=$currentState — لا حاجة لإعادة التشغيل")
            VpnLogger.log(TAG, "BootReceiver: skip — VPN state=$currentState (already active)")   // ✅ NEW
            return
        }

        // 2) Always-On VPN فعلي؟
        if (isVpnActive(context)) {
            Log.i(TAG, "VPN نشط على مستوى النظام (Always-On) — لا حاجة")
            VpnLogger.log(TAG, "BootReceiver: skip — system-level VPN active (Always-On)")   // ✅ NEW
            return
        }

        // 3) Auto-start مفعّل؟
        val cpEnabled = try {
            ConfigPersistence.isAutostartEnabled(context)
        } catch (e: Throwable) {
            Log.w(TAG, "ConfigPersistence.isAutostartEnabled failed", e)
            VpnLogger.error(TAG, "BootReceiver: ConfigPersistence.isAutostartEnabled failed", e)   // ✅ NEW
            false
        }
        val appEnabled = (context.applicationContext as? MyVpnApp)?.isAutoStartEnabled() ?: true

        if (!cpEnabled && !appEnabled) {
            Log.i(TAG, "Auto-start معطّل (cp=$cpEnabled, app=$appEnabled)")
            VpnLogger.log(TAG, "BootReceiver: skip — auto_start disabled (cp=$cpEnabled app=$appEnabled)")   // ✅ NEW
            return
        }
        Log.d(TAG, "Auto-start enabled (cp=$cpEnabled, app=$appEnabled)")
        VpnLogger.log(TAG, "BootReceiver: auto_start enabled (cp=$cpEnabled app=$appEnabled)")   // ✅ NEW

        // 4) إعدادات محفوظة؟
        val config = try {
            ConfigPersistence.loadLastConfig(context)
        } catch (e: Throwable) {
            Log.w(TAG, "loadLastConfig failed", e)
            VpnLogger.error(TAG, "BootReceiver: loadLastConfig failed", e)   // ✅ NEW
            null
        }
        if (config == null) {
            Log.w(TAG, "لا توجد إعدادات محفوظة")
            VpnLogger.log(TAG, "BootReceiver: skip — no saved config")   // ✅ NEW
            NotificationErrorLogger.log(
                context, "BootReceiver/noConfig", null, "last config is null"
            )
            return
        }
        Log.i(TAG, "loaded last config keys=${config.keys}")
        VpnLogger.log(TAG, "BootReceiver: loaded config keys=${config.keys}")   // ✅ NEW

        // 5) صلاحية VPN؟
        val prepareIntent = VpnService.prepare(context)
        if (prepareIntent != null) {
            Log.w(TAG, "صلاحية VPN غير ممنوحة — لن يبدأ auto-start")
            VpnLogger.log(TAG, "BootReceiver: skip — VPN permission not granted")   // ✅ NEW
            NotificationErrorLogger.log(
                context, "BootReceiver/noVpnPermission", null,
                "prepare() returned non-null on boot"
            )
            showAutostartNeedsPermissionNotification(context)
            return
        }

        // 6) شغّل الخدمة
        Log.i(TAG, "بدء VPN تلقائياً")
        VpnLogger.log(TAG, "BootReceiver: starting VPN service (auto-start)")   // ✅ NEW
        try {
            MyVpnService.start(context, config)
            Log.i(TAG, "MyVpnService.start dispatched OK")
            VpnLogger.log(TAG, "BootReceiver: MyVpnService.start dispatched OK")   // ✅ NEW
            VpnLogger.state("IDLE", "START_REQUESTED", "BootReceiver/autostart")   // ✅ NEW
            (context.applicationContext as? MyVpnApp)?.recordStartAttempt()
        } catch (e: android.app.ForegroundServiceStartNotAllowedException) {
            Log.e(TAG, "ForegroundServiceStartNotAllowedException", e)
            VpnLogger.error(TAG, "BootReceiver: FGS start not allowed on Android 12+", e)   // ✅ NEW
            NotificationErrorLogger.log(
                context, "BootReceiver/FGSNotAllowed", e,
                "Android 12+ restricts FGS start from BOOT_COMPLETED. " +
                    "Recommend enabling Always-On VPN in system settings."
            )
            showAutostartBlockedNotification(context)
        } catch (e: Throwable) {
            Log.e(TAG, "autostart failed", e)
            VpnLogger.error(TAG, "BootReceiver: autostart failed", e)   // ✅ NEW
            NotificationErrorLogger.log(context, "BootReceiver/start", e)

            // ✅ شبكة أمان: جدولة إعادة تشغيل عبر Alarm + JobScheduler
            try {
                ServiceRestartReceiver.scheduleAlarm(context, 2)
                ServiceRestartReceiver.scheduleJob(context, 120_000L)   // ✅ NEW
                Log.i(TAG, "BootReceiver: scheduled restart fallback in 2min")
                VpnLogger.log(TAG, "BootReceiver: scheduled restart fallback in 2min")   // ✅ NEW
            } catch (se: Throwable) {
                Log.w(TAG, "BootReceiver: scheduleAlarm failed", se)
                VpnLogger.error(TAG, "BootReceiver: scheduleAlarm failed", se)   // ✅ NEW
            }
        }
    }

    /// ✅ فحص Always-On VPN الحقيقي
    private fun isVpnActive(context: Context): Boolean {
        return try {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            cm.allNetworks.any { n ->
                cm.getNetworkCapabilities(n)?.hasTransport(
                    NetworkCapabilities.TRANSPORT_VPN
                ) == true
            }
        } catch (e: Throwable) {
            VpnLogger.error(TAG, "BootReceiver: isVpnActive check failed", e)   // ✅ NEW
            false
        }
    }

    // ------------------------------------------------------------------
    // إشعارات
    // ------------------------------------------------------------------

    private fun ensureChannel(context: Context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ch = NotificationChannel(
                AUTOSTART_CHANNEL_ID,
                "Auto-start",
                NotificationManager.IMPORTANCE_DEFAULT
            ).apply {
                description = "إشعارات عند فشل التشغيل التلقائي لـ VPN"
            }
            (context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager)
                .createNotificationChannel(ch)
        }
    }

    private fun canPostNotifications(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return true
        return ContextCompat.checkSelfPermission(
            context, android.Manifest.permission.POST_NOTIFICATIONS
        ) == PackageManager.PERMISSION_GRANTED
    }

    private fun buildNotif(context: Context, title: String, text: String): android.app.Notification {
        val launchIntent = context.packageManager
            .getLaunchIntentForPackage(context.packageName)
            ?.apply { flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP }
        val pi = PendingIntent.getActivity(
            context, 0, launchIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or
                (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M)
                    PendingIntent.FLAG_IMMUTABLE else 0)
        )
        return NotificationCompat.Builder(context, AUTOSTART_CHANNEL_ID)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setSmallIcon(android.R.drawable.ic_dialog_alert)
            .setAutoCancel(true)
            .setContentIntent(pi)
            .build()
    }

    private fun showAutostartNeedsPermissionNotification(context: Context) {
        if (!canPostNotifications(context)) {
            Log.w(TAG, "cannot post notification — POST_NOTIFICATIONS denied")
            VpnLogger.log(TAG, "BootReceiver: cannot post notif — POST_NOTIFICATIONS denied")   // ✅ NEW
            return
        }
        ensureChannel(context)
        try {
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.notify(
                AUTOSTART_NOTIF_ID,
                buildNotif(
                    context,
                    "VPN يحتاج صلاحية",
                    "افتح التطبيق لمنح صلاحية VPN ليعمل تلقائياً."
                )
            )
            VpnLogger.log(TAG, "BootReceiver: showed 'VPN permission needed' notification")   // ✅ NEW
        } catch (e: Throwable) {
            VpnLogger.error(TAG, "BootReceiver: showNotifPermission failed", e)   // ✅ NEW
            NotificationErrorLogger.log(context, "BootReceiver/showNotifPermission", e)
        }
    }

    private fun showAutostartBlockedNotification(context: Context) {
        if (!canPostNotifications(context)) {
            Log.w(TAG, "cannot post notification — POST_NOTIFICATIONS denied")
            VpnLogger.log(TAG, "BootReceiver: cannot post notif — POST_NOTIFICATIONS denied")   // ✅ NEW
            return
        }
        ensureChannel(context)
        try {
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.notify(
                AUTOSTART_NOTIF_ID,
                buildNotif(
                    context,
                    "لم يبدأ VPN تلقائياً",
                    "فعّل \"Always-On VPN\" من إعدادات النظام، أو افتح التطبيق واتصل يدوياً."
                )
            )
            VpnLogger.log(TAG, "BootReceiver: showed 'VPN blocked' notification")   // ✅ NEW
        } catch (e: Throwable) {
            VpnLogger.error(TAG, "BootReceiver: showNotifBlocked failed", e)   // ✅ NEW
            NotificationErrorLogger.log(context, "BootReceiver/showNotifBlocked", e)
        }
    }
}
