package gamalsolutions.syria.syrgovervpn

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.util.Log
import com.wireguard.android.backend.Tunnel

/**
 * فحص صحة النفق + Kill Switch.
 *
 * يُستدعى من MethodChannel handler في MainActivity.
 *
 * ✅ الإصلاحات:
 *  - probeHealth يفحص الشبكة الحقيقية (غير VPN)
 *  - probeHealth يفحص NET_CAPABILITY_VALIDATED
 *  - probeHealth يعيد "down" إذا appContext == null
 *  - setKillSwitch يطبق التغيير فوراً (kick) إذا كان النفق نشطاً
 *  - isKillSwitchActive يستخدم cache (@Volatile)
 */
object MyVpnHealth {
    private const val TAG = "VPN_HEALTH"

    // ── Health ──────────────────────────────────────────────
    /**
     * يعيد: "good" | "suspect" | "down"
     *
     * المنطق:
     * - إذا لم تكن الخدمة تعمل → down
     * - إذا لم يكن هناك شبكة حقيقية (غير VPN) → down
     * - إذا كانت الشبكة الحقيقية غير validated → down
     * - إذا كان النفق UP → good
     * - إذا كان النفق DOWN → down
     * - غير ذلك → suspect
     */
    fun probeHealth(): String {
        if (!MyVpnService.isRunning) {
            Log.d(TAG, "probeHealth: service not running → down")
            return "down"
        }

        // ✅ down وليس suspect
        val ctx = MyVpnService.appContext ?: return "down"

        val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            ?: return "down"

        // ✅ ابحث عن شبكة حقيقية (غير VPN)
        val realNetwork = cm.allNetworks.firstOrNull { n ->
            val c = cm.getNetworkCapabilities(n)
            c != null &&
                !c.hasTransport(NetworkCapabilities.TRANSPORT_VPN) &&
                c.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        }

        if (realNetwork == null) {
            Log.d(TAG, "probeHealth: no real network → down")
            return "down"
        }

        val caps = cm.getNetworkCapabilities(realNetwork)
        val hasInternet = caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true
        val isValidated = caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true

        if (!hasInternet || !isValidated) {
            Log.d(TAG, "probeHealth: no internet (internet=$hasInternet validated=$isValidated) → down")
            return "down"
        }

        // ✅ فحص النفق
        return when (MyVpnService.currentTunnelState) {
            Tunnel.State.UP -> "good"
            Tunnel.State.DOWN -> "down"
            else -> "suspect"
        }
    }

    // ── Kill Switch ─────────────────────────────────────────
    private const val KS_PREF = "vpn_kill_switch"
    private const val KS_KEY = "active"

    @Volatile private var _killSwitchActive: Boolean? = null

    fun setKillSwitch(ctx: Context, enabled: Boolean) {
        val prefs = ctx.getSharedPreferences(KS_PREF, Context.MODE_PRIVATE)
        val current = prefs.getBoolean(KS_KEY, false)

        if (current == enabled) {
            Log.d(TAG, "setKillSwitch($enabled): already in that state")
            return
        }

        prefs.edit().putBoolean(KS_KEY, enabled).apply()
        _killSwitchActive = enabled  // ✅ حدّث الـ cache
        Log.d(TAG, "setKillSwitch($enabled): saved")

        // ✅ إذا كان النفق نشطاً، أعد بناءه لتطبيق Kill Switch
        if (MyVpnService.isRunning && MyVpnService.currentTunnelState == Tunnel.State.UP) {
            Log.d(TAG, "setKillSwitch: tunnel is UP — triggering reconnect to apply")
            try {
                MyVpnService.kick()
            } catch (e: Throwable) {
                Log.e(TAG, "setKillSwitch: kick failed", e)
            }
        } else {
            Log.d(TAG, "setKillSwitch: tunnel not UP — will apply on next connect")
        }
    }

    fun isKillSwitchActive(ctx: Context): Boolean {
        // ✅ cache
        _killSwitchActive?.let { return it }

        val prefs = ctx.getSharedPreferences(KS_PREF, Context.MODE_PRIVATE)
        val value = prefs.getBoolean(KS_KEY, false)
        _killSwitchActive = value
        return value
    }
}
