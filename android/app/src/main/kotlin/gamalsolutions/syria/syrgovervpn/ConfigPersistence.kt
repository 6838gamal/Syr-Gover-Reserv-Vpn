package gamalsolutions.syria.syrgovervpn

import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import org.json.JSONObject

object ConfigPersistence {

    private const val TAG = "VPN_TAG"
    private const val PREFS_ENCRYPTED = "vpn_prefs_encrypted"
    private const val PREFS_PLAIN = "vpn_prefs_plain"
    private const val PREFS_ENCRYPTED_FALLBACK = "${PREFS_ENCRYPTED}_plain"
    private const val KEY_LAST = "last_config"
    private const val KEY_SELECTED = "selected_config"

    @Volatile private var cachedEncrypted: SharedPreferences? = null
    @Volatile private var cachedPlain: SharedPreferences? = null
    @Volatile private var prefsMode: String? = null

    private fun encryptedPrefs(ctx: Context): SharedPreferences {
        cachedEncrypted?.let { return it }
        synchronized(this) {
            cachedEncrypted?.let { return it }
            val masterKey = MasterKey.Builder(ctx)
                .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
                .build()
            val p = EncryptedSharedPreferences.create(
                ctx,
                PREFS_ENCRYPTED,
                masterKey,
                EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
                EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
            )
            cachedEncrypted = p
            return p
        }
    }

    private fun plainPrefs(ctx: Context): SharedPreferences {
        cachedPlain?.let { return it }
        synchronized(this) {
            cachedPlain?.let { return it }
            val p = ctx.getSharedPreferences(PREFS_PLAIN, Context.MODE_PRIVATE)
            cachedPlain = p
            return p
        }
    }

    /**
     * ✅ thread-safe: كل القراءة/الكتابة لـ prefsMode داخل synchronized(this)
     * ✅ عند فشل encrypted، نحدّث prefsMode = "plain" لتجنب المحاولات المتكررة
     */
    private fun safeEncryptedPrefs(ctx: Context): SharedPreferences {
        synchronized(this) {
            when (prefsMode) {
                "encrypted" -> {
                    return try {
                        encryptedPrefs(ctx)
                    } catch (e: Throwable) {
                        Log.e(TAG, "safeEncryptedPrefs: encrypted mode but failed — fallback", e)
                        prefsMode = "plain"
                        ctx.getSharedPreferences(PREFS_ENCRYPTED_FALLBACK, Context.MODE_PRIVATE)
                    }
                }
                "plain" -> {
                    return ctx.getSharedPreferences(PREFS_ENCRYPTED_FALLBACK, Context.MODE_PRIVATE)
                }
            }
            return try {
                val p = encryptedPrefs(ctx)
                prefsMode = "encrypted"
                p
            } catch (e: Throwable) {
                Log.e(TAG, "EncryptedSharedPreferences failed, falling back to plain prefs", e)
                try {
                    NotificationErrorLogger.log(
                        ctx, "ConfigPersistence/safeEncryptedPrefs", e,
                        "fallback to plain prefs for encrypted data"
                    )
                } catch (_: Throwable) {}
                prefsMode = "plain"
                ctx.getSharedPreferences(PREFS_ENCRYPTED_FALLBACK, Context.MODE_PRIVATE)
            }
        }
    }

    private fun mapToJson(args: Map<String, Any>): String {
        val json = JSONObject()
        args.forEach { (k, v) ->
            when (v) {
                is Int -> json.put(k, v)
                is Long -> json.put(k, v)
                is Boolean -> json.put(k, v)
                is Double -> json.put(k, v)
                is Float -> json.put(k, v.toDouble())
                is String -> json.put(k, v)
                else -> json.put(k, v.toString())
            }
        }
        return json.toString()
    }

    /**
     * ✅ يقرأ الأنواع الصحيحة للمفاتيح المعروفة (mtu, persistentKeepalive)
     */
    private fun jsonToMap(raw: String): Map<String, Any> {
        val json = JSONObject(raw)
        val map = mutableMapOf<String, Any>()
        json.keys().forEach { k ->
            when (k) {
                "mtu", "persistentKeepalive" -> {
                    // ✅ هذه int
                    map[k] = json.getInt(k)
                }
                else -> {
                    when (val v = json.get(k)) {
                        is Int -> map[k] = v
                        is Long -> map[k] = v
                        is Boolean -> map[k] = v
                        is Double -> map[k] = v
                        is String -> map[k] = v
                        else -> map[k] = v.toString()
                    }
                }
            }
        }
        return map
    }

    private fun saveKey(ctx: Context, key: String, args: Map<String, Any>) {
        try {
            val ok = safeEncryptedPrefs(ctx).edit().putString(key, mapToJson(args)).commit()
            if (!ok) {
                Log.w(TAG, "saveKey($key): commit failed")
            } else {
                Log.d(TAG, "saveKey($key): keys=${args.keys}")
            }
        } catch (e: Exception) {
            Log.e(TAG, "saveKey($key) failed", e)
            NotificationErrorLogger.log(ctx, "ConfigPersistence/saveKey/$key", e)
        }
    }

    private fun loadKey(ctx: Context, key: String): Map<String, Any>? {
        var raw: String? = null
        try {
            raw = safeEncryptedPrefs(ctx).getString(key, null)
        } catch (e: Throwable) {
            Log.w(TAG, "loadKey($key): primary read failed", e)
        }
        // ✅ حاول fallback فقط إذا لم نكن في وضع encrypted
        if (raw == null && prefsMode != "encrypted") {
            try {
                raw = ctx.getSharedPreferences(PREFS_ENCRYPTED_FALLBACK, Context.MODE_PRIVATE)
                    .getString(key, null)
            } catch (e: Throwable) {
                Log.w(TAG, "loadKey($key): fallback read failed", e)
            }
        }
        if (raw == null) return null
        return try {
            val m = jsonToMap(raw)
            Log.d(TAG, "loadKey($key): keys=${m.keys}")
            m
        } catch (e: Exception) {
            Log.e(TAG, "loadKey($key) failed", e)
            NotificationErrorLogger.log(ctx, "ConfigPersistence/loadKey/$key", e)
            null
        }
    }

    private fun clearKey(ctx: Context, key: String) {
        try {
            safeEncryptedPrefs(ctx).edit().remove(key).commit()
            try {
                ctx.getSharedPreferences(PREFS_ENCRYPTED_FALLBACK, Context.MODE_PRIVATE)
                    .edit().remove(key).commit()
            } catch (_: Throwable) {}
            Log.d(TAG, "clearKey($key) done")
        } catch (e: Exception) {
            Log.e(TAG, "clearKey($key) failed", e)
            NotificationErrorLogger.log(ctx, "ConfigPersistence/clearKey/$key", e)
        }
    }

    // ------------------------------------------------------------------
    // آخر إعداد (يُمسح عند disconnect)
    // ------------------------------------------------------------------

    fun saveLastConfig(ctx: Context, args: Map<String, Any>) = saveKey(ctx, KEY_LAST, args)
    fun loadLastConfig(ctx: Context): Map<String, Any>? = loadKey(ctx, KEY_LAST)
    fun clearLastConfig(ctx: Context) = clearKey(ctx, KEY_LAST)

    // ------------------------------------------------------------------
    // الإعداد المحدد حاليًا — لا يُمسح عند disconnect
    // ------------------------------------------------------------------

    fun saveSelectedConfig(ctx: Context, args: Map<String, Any>) = saveKey(ctx, KEY_SELECTED, args)
    fun loadSelectedConfig(ctx: Context): Map<String, Any>? = loadKey(ctx, KEY_SELECTED)
    fun clearSelectedConfig(ctx: Context) = clearKey(ctx, KEY_SELECTED)

    // ------------------------------------------------------------------
    // Auto-start — مفوّض إلى MyVpnApp.instance (مصدر واحد)
    // ------------------------------------------------------------------

    fun setAutostart(ctx: Context, enabled: Boolean) {
        try {
            MyVpnApp.instance?.setAutoStart(enabled)
            Log.d(TAG, "setAutostart: $enabled (via MyVpnApp.instance)")
        } catch (e: Exception) {
            Log.e(TAG, "setAutostart failed", e)
            NotificationErrorLogger.log(ctx, "ConfigPersistence/setAutostart", e)
        }
    }

    fun isAutostartEnabled(ctx: Context): Boolean {
        return try {
            MyVpnApp.instance?.isAutoStartEnabled() ?: true
        } catch (e: Exception) {
            Log.e(TAG, "isAutostartEnabled failed", e)
            true
        }
    }
}
