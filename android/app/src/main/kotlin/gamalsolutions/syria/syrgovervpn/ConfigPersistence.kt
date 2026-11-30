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

    // ✅ لم نعد نحتفظ بمفتاح autostart هنا — المصدر الوحيد هو MyVpnApp.

    @Volatile private var cachedEncrypted: SharedPreferences? = null
    @Volatile private var cachedPlain: SharedPreferences? = null

    // ✅ تثبيت وضع التخزين عند أول استدعاء لمنع التضارب
    @Volatile private var prefsMode: String? = null  // "encrypted" أو "plain"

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

    /// prefs عادية — تعمل دائماً، حتى قبل فتح القفل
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
     * ✅ تم الإصلاح: نثبت الوضع عند أول استدعاء حتى لا نكتب في مكان ونقرأ من آخر.
     */
    private fun safeEncryptedPrefs(ctx: Context): SharedPreferences {
        when (prefsMode) {
            "encrypted" -> {
                return try { encryptedPrefs(ctx) }
                catch (e: Throwable) {
                    Log.e(TAG, "safeEncryptedPrefs: encrypted mode but failed — fallback", e)
                    ctx.getSharedPreferences(PREFS_ENCRYPTED_FALLBACK, Context.MODE_PRIVATE)
                }
            }
            "plain" -> {
                return ctx.getSharedPreferences(PREFS_ENCRYPTED_FALLBACK, Context.MODE_PRIVATE)
            }
        }

        // أول استدعاء — جرّب التشفير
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

    // ------------------------------------------------------------------
    // حفظ / تحميل آخر إعداد (يبقى مشفراً)
    // ------------------------------------------------------------------

    fun saveLastConfig(ctx: Context, args: Map<String, Any>) {
        try {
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
            safeEncryptedPrefs(ctx).edit().putString(KEY_LAST, json.toString()).apply()
            Log.d(TAG, "saveLastConfig (encrypted): keys=${args.keys}")
        } catch (e: Exception) {
            Log.e(TAG, "saveLastConfig failed", e)
            NotificationErrorLogger.log(ctx, "ConfigPersistence/saveLastConfig", e)
        }
    }

    /**
     * ✅ تم الإصلاح: نقرأ من المشفر أولاً، ثم من fallback إذا لزم.
     *    هذا يضمن ألا نفقد الإعدادات إذا تغيّر وضع التخزين بين الجلسات.
     */
    fun loadLastConfig(ctx: Context): Map<String, Any>? {
        // جرّب المشفر أولاً (أو الوضع المثبت)
        var raw: String? = null
        try {
            raw = safeEncryptedPrefs(ctx).getString(KEY_LAST, null)
        } catch (e: Throwable) {
            Log.w(TAG, "loadLastConfig: primary read failed", e)
        }

        // إذا لم يوجد، جرّب fallback
        if (raw == null) {
            try {
                raw = ctx.getSharedPreferences(PREFS_ENCRYPTED_FALLBACK, Context.MODE_PRIVATE)
                    .getString(KEY_LAST, null)
            } catch (e: Throwable) {
                Log.w(TAG, "loadLastConfig: fallback read failed", e)
            }
        }

        if (raw == null) return null

        return try {
            val json = JSONObject(raw)
            val map = mutableMapOf<String, Any>()
            json.keys().forEach { k ->
                when (val v = json.get(k)) {
                    is Int -> map[k] = v
                    is Long -> map[k] = v
                    is Boolean -> map[k] = v
                    is Double ->
                        if (v == v.toLong().toDouble() &&
                            v >= Int.MIN_VALUE.toDouble() &&
                            v <= Int.MAX_VALUE.toDouble())
                            map[k] = v.toInt()
                        else map[k] = v
                    is String -> map[k] = v
                    else -> map[k] = v.toString()
                }
            }
            Log.d(TAG, "loadLastConfig: keys=${map.keys}")
            map
        } catch (e: Exception) {
            Log.e(TAG, "loadLastConfig failed", e)
            NotificationErrorLogger.log(ctx, "ConfigPersistence/loadLastConfig", e)
            null
        }
    }

    fun clearLastConfig(ctx: Context) {
        try {
            safeEncryptedPrefs(ctx).edit().remove(KEY_LAST).apply()
            // نظّف fallback أيضاً
            try {
                ctx.getSharedPreferences(PREFS_ENCRYPTED_FALLBACK, Context.MODE_PRIVATE)
                    .edit().remove(KEY_LAST).apply()
            } catch (_: Throwable) {}
            Log.d(TAG, "clearLastConfig done")
        } catch (e: Exception) {
            Log.e(TAG, "clearLastConfig failed", e)
            NotificationErrorLogger.log(ctx, "ConfigPersistence/clearLastConfig", e)
        }
    }

    // ------------------------------------------------------------------
    // Auto-start — ✅ الآن مفوّض بالكامل إلى MyVpnApp (مصدر واحد)
    // ------------------------------------------------------------------

    fun setAutostart(ctx: Context, enabled: Boolean) {
        try {
            // اكتب في MyVpnApp فقط — هو مصدر الحقيقة
            (ctx.applicationContext as? MyVpnApp)?.setAutoStart(enabled)
            Log.d(TAG, "setAutostart: $enabled (via MyVpnApp)")
        } catch (e: Exception) {
            Log.e(TAG, "setAutostart failed", e)
            NotificationErrorLogger.log(ctx, "ConfigPersistence/setAutostart", e)
        }
    }

    fun isAutostartEnabled(ctx: Context): Boolean {
        return try {
            (ctx.applicationContext as? MyVpnApp)?.isAutoStartEnabled() ?: true
        } catch (e: Exception) {
            Log.e(TAG, "isAutostartEnabled failed", e)
            true
        }
    }
}
