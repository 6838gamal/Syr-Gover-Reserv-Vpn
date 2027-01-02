package gamalsolutions.syria.syrgovervpn

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import io.flutter.plugin.common.EventChannel

object VpnStateBus {
    private const val TAG = "VPN_TAG"
    private const val PREFS_NAME = "vpn_state_prefs"
    private const val KEY_LAST_ERROR = "last_error_message"
    private const val KEY_LAST_CONFIG = "last_config_name"

    @Volatile var sink: EventChannel.EventSink? = null
    @Volatile private var appContext: Context? = null

    @Volatile private var _state: String = "disconnected"
    @Volatile private var _message: String? = null
    @Volatile private var _configName: String? = null

    private val mainHandler = Handler(Looper.getMainLooper())
    private val stateLock = Any()
    private val prefsLock = Any()

    fun init(ctx: Context) {
        synchronized(stateLock) {
            if (appContext != null) {
                Log.d(TAG, "VpnStateBus.init: already initialized")
                return
            }
            appContext = ctx.applicationContext
            _configName = appContext
                ?.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                ?.getString(KEY_LAST_CONFIG, null)
            Log.d(TAG, "VpnStateBus.init: restored configName=$_configName")
        }
    }

    /**
     * ✅ snapshotLocked: لا تعيد "disconnected" إذا _state == "connecting"
     *    (لأن VPN سيعود)
     */
    private fun snapshotLocked(): Map<String, Any?> {
        val running = try { MyVpnService.isRunning } catch (_: Throwable) { false }

        val actualState = when {
            !running && _state != "disconnected" && _state != "connecting" -> "disconnected"
            else -> _state
        }

        return mapOf(
            "state" to actualState,
            "status" to actualState,
            "message" to _message,
            "error" to _message,
            "configName" to _configName,
        )
    }

    fun snapshot(): Map<String, Any?> = synchronized(stateLock) { snapshotLocked() }

    fun emit(state: String, message: String? = null, configName: String? = null) {
        val snap: Map<String, Any?>
        val currentSink: EventChannel.EventSink?
        val prefsUpdate: (() -> Unit)?

        synchronized(stateLock) {
            val newConfig = when {
                state == "disconnected" || state == "error" -> null
                configName != null -> configName
                else -> _configName
            }

            if (state == _state && message == _message && newConfig == _configName) {
                Log.d(TAG, "emit skipped (no change): state=$state")
                return
            }

            Log.d(TAG, "VpnStateBus.emit: state=$state msg=$message config=$newConfig")
            _state = state
            _message = message
            _configName = newConfig

            snap = snapshotLocked()
            currentSink = sink

            prefsUpdate = {
                val prefs = appContext?.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                if (state == "error" && message != null) {
                    prefs?.edit()?.putString(KEY_LAST_ERROR, message)?.apply()
                }
                if (newConfig != null) {
                    prefs?.edit()?.putString(KEY_LAST_CONFIG, newConfig)?.apply()
                } else {
                    prefs?.edit()?.remove(KEY_LAST_CONFIG)?.apply()
                }
            }
        }

        prefsUpdate?.invoke()

        mainHandler.post {
            try {
                currentSink?.success(snap)
            } catch (e: Throwable) {
                Log.w(TAG, "sink.success failed (sink likely closed): ${e.message}")
            }
        }
    }

    /**
     * ✅ attachSink: يرسل snapshot() (الذي يحتوي على الحالة الحالية)
     *    هذا يضمن أن Flutter يحصل على "connected" إذا كان VPN نشطاً
     */
    fun attachSink(newSink: EventChannel.EventSink?) {
        val snap: Map<String, Any?>?
        synchronized(stateLock) {
            sink = newSink
            snap = if (newSink != null) snapshotLocked() else null
        }
        if (newSink != null && snap != null) {
            mainHandler.post {
                try { newSink.success(snap) } catch (_: Throwable) {}
            }
        }
    }

    fun peekPendingError(): String? {
        synchronized(prefsLock) {
            return appContext?.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                ?.getString(KEY_LAST_ERROR, null)
        }
    }

    fun consumePendingError(): String? {
        synchronized(prefsLock) {
            val prefs = appContext?.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE) ?: return null
            val err = prefs.getString(KEY_LAST_ERROR, null)
            if (err != null) {
                prefs.edit().remove(KEY_LAST_ERROR).apply()
            }
            return err
        }
    }

    fun reset() {
        val snap: Map<String, Any?>
        val currentSink: EventChannel.EventSink?

        synchronized(stateLock) {
            _state = "disconnected"
            _message = null
            _configName = null
            appContext?.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                ?.edit()?.remove(KEY_LAST_ERROR)?.remove(KEY_LAST_CONFIG)?.apply()
            snap = snapshotLocked()
            currentSink = sink
        }

        mainHandler.post {
            try { currentSink?.success(snap) } catch (_: Throwable) {}
        }
    }
}
