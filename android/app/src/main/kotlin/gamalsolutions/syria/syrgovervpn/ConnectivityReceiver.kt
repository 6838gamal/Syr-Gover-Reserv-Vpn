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
 * عند عودة الشبكة وكان النفق UP → يستدعي kick() لإعادة الاتصال.
 */
class ConnectivityReceiver : BroadcastReceiver() {

    companion object {
        private const val TAG = "VPN_TAG"
    }

    override fun onReceive(context: Context, intent: Intent) {
        val app = context.applicationContext as? MyVpnApp
        if (app?.isAutoStartEnabled() != true) return

        val hasNet = hasInternet(context)
        Log.d(TAG, "ConnectivityReceiver: hasInternet=$hasNet")

        if (!hasNet) {
            // لا نفعل شيئاً — WireGuard سيكتشف انقطاع الشبكة بنفسه
            return
        }

        // عادت الشبكة: إذا كانت الخدمة تعمل والنفق ليس UP → أعد المحاولة
        if (MyVpnService.isRunning) {
            try {
                MyVpnService.kick()
                Log.d(TAG, "ConnectivityReceiver: kick() called")
            } catch (e: Throwable) {
                Log.w(TAG, "ConnectivityReceiver kick failed", e)
                NotificationErrorLogger.log(context, "ConnectivityReceiver/kick", e)
            }
        } else {
            // الخدمة متوقفة لكن auto_start مفعّل → أعد تشغيلها
            try {
                val i = Intent(context, MyVpnService::class.java).apply {
                    action = "connect"
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    context.startForegroundService(i)
                } else {
                    context.startService(i)
                }
                Log.d(TAG, "ConnectivityReceiver: restarted service")
            } catch (e: Throwable) {
                Log.w(TAG, "ConnectivityReceiver restart failed", e)
                NotificationErrorLogger.log(context, "ConnectivityReceiver/restart", e)
            }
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
