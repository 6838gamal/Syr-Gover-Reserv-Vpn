# ============================================================
# WireGuard — احتفظ بكل شيء لأنها تستخدم Reflection/JNI
# ============================================================
-keep class com.wireguard.** { *; }
-keepclassmembers class com.wireguard.** { *; }
-dontwarn com.wireguard.**

# ============================================================
# Kotlin Coroutines
# ============================================================
-keepclassmembers class kotlinx.coroutines.** {
    volatile <fields>;
}
-keep class kotlin.coroutines.SafeContinuation { *; }
-dontwarn kotlinx.coroutines.**

# ============================================================
# Flutter Engine
# ============================================================
-keep class io.flutter.** { *; }
-keep class io.flutter.plugins.** { *; }
-keep class io.flutter.embedding.** { *; }
-dontwarn io.flutter.**

# ============================================================
# AndroidX Security Crypto (EncryptedSharedPreferences)
# ============================================================
-keep class androidx.security.crypto.** { *; }
-keep class com.google.crypto.tink.** { *; }
-dontwarn com.google.crypto.tink.**

# ============================================================
# AndroidX Lifecycle (ProcessLifecycleOwner)
# ============================================================
-keep class androidx.lifecycle.** { *; }
-dontwarn androidx.lifecycle.**

# ============================================================
# تطبيقك
# ============================================================
-keep class gamalsolutions.syria.syrgovervpn.** { *; }

# ============================================================
# منع تحذيرات شائعة
# ============================================================
-dontwarn org.jetbrains.**
-dontwarn javax.annotation.**
-dontwarn kotlin.**

# ============================================================
# الحفاظ على أسماء Native Methods
# ============================================================
-keepclasseswithmembernames class * {
    native <methods>;
}
