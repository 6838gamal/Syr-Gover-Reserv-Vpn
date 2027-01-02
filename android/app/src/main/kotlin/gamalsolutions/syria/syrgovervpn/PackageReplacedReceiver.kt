package gamalsolutions.syria.syrgovervpn

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.util.Log
import com.wireguard.android.backend.Tunnel

class PackageReplacedReceiver : BroadcastReceiver() {

    companion object {
        private const val TAG = "VPN_TAG"
    }

    override fun onReceive(context: Context, intent: Intent) {
        // ✅ أعد تسمية المتغير المحلي إلى intentAction
        val intentAction = intent.action
        Log.i(TAG, "PackageReplacedReceiver: $intentAction")

        if (intentAction != Intent.ACTION_MY_PACKAGE_REPLACED) {
            Log.w(TAG, "PackageReplacedReceiver: unexpected action $intentAction — ignoring")
            return
        }

        val appContext = context.applicationContext
        val app = appContext as? MyVpnApp ?: run {
            Log.w(TAG, "PackageReplacedReceiver: applicationContext is not MyVpnApp — skip")
            return
        }

        // 1. فحص auto_start
        if (!app.isAutoStartEnabled()) {
            Log.i(TAG, "PackageReplacedReceiver: auto_start disabled — skip")
            return
        }

        // 2. فحص lastStopReason
        val lastStopReason = app.getLastStopReason()
        val wasManualStop = lastStopReason == "manual_stop" || lastStopReason == "revoked"
        if (wasManualStop) {
            Log.i(TAG, "PackageReplacedReceiver: manual stop ($lastStopReason) — skip")
            return
        }

        // 3. الخدمة تعمل والنفق UP؟ لا داعي
        val isVpnActuallyUp = try {
            MyVpnService.isRunning && MyVpnService.currentTunnelState == Tunnel.State.UP
        } catch (_: Throwable) { false }

        if (isVpnActuallyUp) {
            Log.i(TAG, "PackageReplacedReceiver: VPN already UP — skip")
            return
        }

        // 4. إعدادات محفوظة؟
        val hasConfig = try {
            ConfigPersistence.loadLastConfig(appContext) != null ||
                ConfigPersistence.loadSelectedConfig(appContext) != null
        } catch (_: Throwable) { false }
        if (!hasConfig) {
            Log.i(TAG, "PackageReplacedReceiver: no saved/selected config — skip")
            return
        }

        // 5. صلاحية VPN؟
        if (android.net.VpnService.prepare(appContext) != null) {
            Log.w(TAG, "PackageReplacedReceiver: VPN permission missing — skip")
            return
        }

        // 6. ✅ استخدم Intent مباشرة بدلاً من apply
        val svc = Intent(appContext, MyVpnService::class.java)
        svc.action = MyVpnService.ACTION_START

        // ✅ سجّل المحاولة قبل start
        app.recordStartAttempt()

        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                appContext.startForegroundService(svc)
            } else {
                appContext.startService(svc)
            }
            Log.i(TAG, "PackageReplacedReceiver: VPN service started")
        } catch (e: android.app.ForegroundServiceStartNotAllowedException) {
            Log.e(TAG, "PackageReplacedReceiver: startForegroundService not allowed", e)
            NotificationErrorLogger.log(appContext, "PackageReplacedReceiver/startNotAllowed", e)
            try {
                ServiceRestartReceiver.scheduleAlarm(appContext, 120_000L)
            } catch (_: Throwable) {}
        } catch (e: Throwable) {
            Log.e(TAG, "PackageReplacedReceiver: start failed", e)
            NotificationErrorLogger.log(appContext, "PackageReplacedReceiver/start", e)
            try {
                ServiceRestartReceiver.scheduleAlarm(appContext, 120_000L)
            } catch (_: Throwable) {}
        }
    }
}
