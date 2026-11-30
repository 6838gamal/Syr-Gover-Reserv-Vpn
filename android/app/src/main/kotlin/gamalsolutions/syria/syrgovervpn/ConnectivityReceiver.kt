package gamalsolutions.syria.syrgovervpn

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.util.Log

/**
 * يراقب تغيّر الشبكة (Wi-Fi ↔ بيانات، أو عودة الشبكة بعد انقطاع).
 *
 * السلوك:
 *  - إذا عادت الشبكة وكانت الخدمة تعمل → يستدعي kick() لإعادة الاتصال.
 *  - إذا عادت الشبكة وكانت الخدمة متوقفة و auto_start مفعّل → يعيد تشغيل الخدمة.
 *  - إذا فُقدت الشبكة → لا يفعل شيئاً (WireGuard يكتشف ذلك بنفسه).
 */
class ConnectivityReceiver : BroadcastReceiver() {

    companion object {
        private const val TAG = "VPN_TAG"
    }

    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action
        Log.d(TAG, "ConnectivityReceiver: action=$action")

        val appContext = context.applicationContext
        val app = appContext as? MyVpnApp

        // ✅ فحص auto_start
        val autoStartEnabled = app?.isAutoStartEnabled() == true
        if (!autoStartEnabled) {
            Log.d(TAG, "ConnectivityReceiver: auto_start disabled — skip")
            return
        }

        // ✅ فحص الشبكة
        val hasNet = hasInternet(appContext)
        Log.d(TAG, "ConnectivityReceiver: hasInternet=$hasNet")

        if (!hasNet) {
            // لا نفعل شيئاً — WireGuard سيكتشف انقطاع الشبكة بنفسه
            return
        }

        // ✅ عادت الشبكة
        if (MyVpnService.isRunning) {
            // الخدمة تعمل → أعد الاتصال عبر kick()
            try {
                Log.d(TAG, "ConnectivityReceiver: VPN running → kick()")
                MyVpnService.kick()
            } catch (e: Throwable) {
                Log.w(TAG, "ConnectivityReceiver: kick failed", e)
                NotificationErrorLogger.log(appContext, "ConnectivityReceiver/kick", e)
            }
        } else {
            // الخدمة متوقفة → أعد تشغيلها إذا كان هناك config محفوظ
            restartVpnIfPossible(appContext, app)
        }
    }

    private fun restartVpnIfPossible(appContext: Context, app: MyVpnApp?) {
        val hasConfig = try {
            ConfigPersistence.loadLastConfig(appContext) != null
        } catch (_: Throwable) {
            false
        }

        if (!hasConfig) {
            Log.d(TAG, "ConnectivityReceiver: no saved config — skip restart")
            return
        }

        if (android.net.VpnService.prepare(appContext) != null) {
            Log.w(TAG, "ConnectivityReceiver: VPN permission missing — skip")
            return
        }

        try {
            Log.d(TAG, "ConnectivityReceiver: restarting VPN service")
            val svc = Intent(appContext, MyVpnService::class.java).apply {
                action = MyVpnService.ACTION_START
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                appContext.startForegroundService(svc)
            } else {
                appContext.startService(svc)
            }
            app?.recordStartAttempt()
        } catch (e: Throwable) {
            Log.w(TAG, "ConnectivityReceiver: restart failed", e)
            NotificationErrorLogger.log(appContext, "ConnectivityReceiver/restart", e)
            // شبكة أمان
            try {
                ServiceRestartReceiver.scheduleAlarm(appContext, 2)
            } catch (_: Throwable) {}
        }
    }

    private fun hasInternet(context: Context): Boolean {
        return try {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                val n = cm.activeNetwork ?: return false
                val c = cm.getNetworkCapabilities(n) ?: return false
                c.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            } else {
                @Suppress("DEPRECATION")
                cm.activeNetworkInfo?.isConnected == true
            }
        } catch (e: Throwable) {
            Log.w(TAG, "hasInternet failed", e)
            false
        }
    }
}
