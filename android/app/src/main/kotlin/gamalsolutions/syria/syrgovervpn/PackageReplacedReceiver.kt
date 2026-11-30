package gamalsolutions.syria.syrgovervpn

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.util.Log

/**
 * يعيد تشغيل خدمة VPN بعد تحديث التطبيق (MY_PACKAGE_REPLACED).
 * يُستدعى عندما يقوم المستخدم بتثبيت نسخة جديدة فوق القديمة.
 */
class PackageReplacedReceiver : BroadcastReceiver() {

    companion object {
        private const val TAG = "VPN_TAG"
    }

    override fun onReceive(context: Context, intent: Intent) {
        Log.i(TAG, "PackageReplacedReceiver: ${intent.action}")

        val appContext = context.applicationContext
        val app = appContext as? MyVpnApp

        // ✅ فحص auto_start
        if (app?.isAutoStartEnabled() != true) {
            Log.i(TAG, "PackageReplacedReceiver: auto_start disabled — skip")
            return
        }

        // ✅ الخدمة تعمل بالفعل؟ لا داعي
        if (MyVpnService.isRunning) {
            Log.i(TAG, "PackageReplacedReceiver: VPN already running — skip")
            return
        }

        // ✅ إعدادات محفوظة؟
        val hasConfig = try {
            ConfigPersistence.loadLastConfig(appContext) != null
        } catch (_: Throwable) { false }
        if (!hasConfig) {
            Log.i(TAG, "PackageReplacedReceiver: no saved config — skip")
            return
        }

        // ✅ صلاحية VPN؟
        if (android.net.VpnService.prepare(appContext) != null) {
            Log.w(TAG, "PackageReplacedReceiver: VPN permission missing — skip")
            return
        }

        // ✅ شغّل الخدمة
        val svc = Intent(appContext, MyVpnService::class.java).apply {
            action = MyVpnService.ACTION_START
        }
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                appContext.startForegroundService(svc)
            } else {
                appContext.startService(svc)
            }
            app?.recordStartAttempt()
            Log.i(TAG, "PackageReplacedReceiver: VPN service started")
        } catch (e: Throwable) {
            Log.e(TAG, "PackageReplacedReceiver: start failed", e)
            NotificationErrorLogger.log(appContext, "PackageReplacedReceiver/start", e)
            // شبكة أمان
            try {
                ServiceRestartReceiver.scheduleAlarm(appContext, 2)
            } catch (_: Throwable) {}
        }
    }
}
