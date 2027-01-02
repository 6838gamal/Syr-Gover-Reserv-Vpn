package gamalsolutions.syria.syrgovervpn

import android.os.SystemClock

object AppLifecycle {
    @Volatile var isForeground: Boolean = false
        private set

    @Volatile var lastChangeMs: Long = 0L
        private set

    fun onForeground() {
        isForeground = true
        lastChangeMs = SystemClock.elapsedRealtime()
    }

    fun onBackground() {
        isForeground = false
        lastChangeMs = SystemClock.elapsedRealtime()
    }

    fun reset() {
        isForeground = false
        lastChangeMs = 0L
    }
}
