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
 * ⚠️ ملاحظة: CONNECTIVITY_CHANGE مهمل من API 24 (Android 7).
 *    هذا الـ Receiver يعمل بشكل موثوق فقط على API < 24.
 *    على API 24+، NetworkMonitor (registerNetworkCallback) يغطي مراقبة الشبكة،
 *    و VpnHealthMonitor يتولى إعادة الاتصال الدوري.
 *
 * السلوك:
 *  - إذا عادت الشبكة وكانت الخدمة تعمل → يستدعي kick() لإعادة الاتصال.
 *  - إذا عادت الشبكة وكانت الخدمة متوقفة و auto_start مفعّل → يعيد تشغيل الخدمة.
 *  - إذا فُقدت الشبكة → لا يفعل شيئاً (WireGuard يكتشف ذلك بنفسه).
 *
 * ✅ الإصلاحات:
 *  - scheduleAlarm(appContext, 120_000L) بدلاً من 2 (ميلي ثانية)
 *  - recordStartAttempt قبل startForegroundService
 *  - فحص lastStopReason (عدم إعادة التشغيل بعد إيقاف يدوي)
 *  - فحص loadLastConfig || loadSelectedConfig
 *  - hasInternet يفحص الشبكة الحقيقية (غير VPN) + VALIDATED
 *  - التحقق من intent.action
 */
class ConnectivityReceiver : BroadcastReceiver() {

    companion object {
        private const val TAG = "VPN_TAG"
    }

    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action
        Log.d(TAG, "ConnectivityReceiver: action=$action")

        // ✅ تحقق من action
        if (action != "android.net.conn.CONNECTIVITY_CHANGE" &&
            action != "android.net.wifi.WIFI_STATE_CHANGED") {
            Log.w(TAG, "ConnectivityReceiver: unexpected action $action — ignoring")
            return
        }

        val appContext = context.applicationContext
        val app = appContext as? MyVpnApp

        // ✅ فحص auto_start
        val autoStartEnabled = app?.isAutoStartEnabled() == true
        if (!autoStartEnabled) {
            Log.d(TAG, "ConnectivityReceiver: auto_start disabled — skip")
            return
        }

        // ✅ فحص lastStopReason (عدم إعادة التشغيل بعد إيقاف يدوي)
        val lastStopReason = app?.getLastStopReason()
        val wasManualStop = lastStopReason == "manual_stop" || lastStopReason == "revoked"
        if (wasManualStop) {
            Log.i(TAG, "ConnectivityReceiver: manual stop ($lastStopReason) — skip")
            return
        }

        // ✅ فحص الشبكة الحقيقية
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
            ConfigPersistence.loadLastConfig(appContext) != null ||
                ConfigPersistence.loadSelectedConfig(appContext) != null
        } catch (_: Throwable) {
            false
        }

        if (!hasConfig) {
            Log.d(TAG, "ConnectivityReceiver: no saved/selected config — skip restart")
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

            // ✅ سجّل المحاولة قبل start
            app?.recordStartAttempt()

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                appContext.startForegroundService(svc)
            } else {
                appContext.startService(svc)
            }
        } catch (e: Throwable) {
            Log.w(TAG, "ConnectivityReceiver: restart failed", e)
            NotificationErrorLogger.log(appContext, "ConnectivityReceiver/restart", e)
            // شبكة أمان
            try {
                ServiceRestartReceiver.scheduleAlarm(appContext, 120_000L)
            } catch (_: Throwable) {}
        }
    }

    /**
     * ✅ يفحص الشبكة الحقيقية (غير VPN) + VALIDATED
     */
    private fun hasInternet(context: Context): Boolean {
        return try {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                // ✅ ابحث عن شبكة حقيقية (غير VPN)
                val realNetwork = cm.allNetworks.firstOrNull { n ->
                    val c = cm.getNetworkCapabilities(n)
                    c != null &&
                        !c.hasTransport(NetworkCapabilities.TRANSPORT_VPN) &&
                        c.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                        c.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
                }
                realNetwork != null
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
