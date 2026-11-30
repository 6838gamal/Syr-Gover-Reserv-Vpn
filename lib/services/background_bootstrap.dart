import 'dart:io' show Platform;

import 'package:flutter/foundation.dart' show kIsWeb, debugPrint;
import 'package:flutter/services.dart' show MethodChannel;
import 'package:permission_handler/permission_handler.dart';

/// يغلّف كل منطق العمل في الخلفية الخاص بـ Android.
/// لا يفعل شيئاً على المنصات الأخرى (Windows/Linux/macOS/Web).
class BackgroundBootstrap {
  static const _channel = MethodChannel('com.example.myvpn/vpn');

  /// يُستدعى مرة واحدة في main() قبل runApp.
  static Future<void> initialize() async {
    if (kIsWeb || !Platform.isAndroid) return;

    debugPrint('[bg] initializing Android background');

    // 1. طلب الصلاحيات الحرجة
    await _requestCriticalPermissions();

    // 2. جدولة watchdog JobScheduler (15 دقيقة)
    await _scheduleJobWatchdog();

    // 3. تفعيل auto_start افتراضياً
    await _setAutoStart(true);

    // 4. إلغاء أي إعادة تشغيل معلقة (لأننا الآن نشطون)
    await _cancelPendingRestart();

    debugPrint('[bg] Android background initialized');
  }

  /// طلب الإشعارات + استثناء البطارية.
  static Future<void> _requestCriticalPermissions() async {
    try {
      // POST_NOTIFICATIONS (Android 13+)
      if (await Permission.notification.isDenied) {
        final r = await Permission.notification.request();
        debugPrint('[bg] notification permission: $r');
      }

      // استثناء البطارية
      if (!await Permission.ignoreBatteryOptimizations.isGranted) {
        final r = await Permission.ignoreBatteryOptimizations.request();
        debugPrint('[bg] battery optimization: $r');

        // إذا رُفض، افتح الحوار المباشر
        if (!r.isGranted) {
          try {
            await _channel.invokeMethod('requestIgnoreBatteryOptimization');
          } catch (e) {
            debugPrint('[bg] requestIgnoreBatteryOptimization failed: $e');
          }
        }
      }
    } catch (e) {
      debugPrint('[bg] _requestCriticalPermissions error: $e');
    }
  }

  static Future<void> _scheduleJobWatchdog() async {
    try {
      await _channel.invokeMethod('scheduleJobWatchdog');
      debugPrint('[bg] watchdog scheduled');
    } catch (e) {
      debugPrint('[bg] scheduleJobWatchdog failed: $e');
    }
  }

  static Future<void> _setAutoStart(bool enabled) async {
    try {
      await _channel.invokeMethod('setAutoStartUnified', {'enabled': enabled});
      // زامن أيضاً مع ConfigPersistence
      await _channel.invokeMethod('setAutostart', {'enabled': enabled});
      debugPrint('[bg] auto_start=$enabled');
    } catch (e) {
      debugPrint('[bg] setAutoStart failed: $e');
    }
  }

  static Future<void> _cancelPendingRestart() async {
    try {
      await _channel.invokeMethod('cancelRestart');
    } catch (_) {
      // لا شيء — قد لا تكون القناة جاهزة بعد
    }
  }

  // ============================================================
  // واجهات للاستخدام من الواجهة (Settings screen)
  // ============================================================

  /// فتح شاشة Autostart على Xiaomi/Huawei/Oppo/...
  static Future<bool> openAutoStartSettings() async {
    if (kIsWeb || !Platform.isAndroid) return false;
    try {
      return await _channel.invokeMethod<bool>('openAutoStartSettings') ?? false;
    } catch (e) {
      debugPrint('[bg] openAutoStartSettings failed: $e');
      return false;
    }
  }

  /// فتح حوار استثناء البطارية المباشر.
  static Future<void> requestIgnoreBatteryOptimization() async {
    if (kIsWeb || !Platform.isAndroid) return;
    try {
      await _channel.invokeMethod('requestIgnoreBatteryOptimization');
    } catch (e) {
      debugPrint('[bg] requestIgnoreBatteryOptimization failed: $e');
    }
  }

  /// هل استثناء البطارية ممنوح؟
  static Future<bool> isBatteryOptimizationIgnored() async {
    if (kIsWeb || !Platform.isAndroid) return true;
    try {
      return await _channel.invokeMethod<bool>(
              'isIgnoringBatteryOptimizations') ??
          false;
    } catch (_) {
      return false;
    }
  }

  /// جدولة إعادة تشغيل عبر AlarmManager.
  static Future<void> scheduleRestart({int minutes = 15}) async {
    if (kIsWeb || !Platform.isAndroid) return;
    try {
      await _channel.invokeMethod('scheduleRestart', {'minutes': minutes});
    } catch (e) {
      debugPrint('[bg] scheduleRestart failed: $e');
    }
  }

  /// إلغاء إعادة تشغيل مجدولة.
  static Future<void> cancelRestart() async {
    if (kIsWeb || !Platform.isAndroid) return;
    try {
      await _channel.invokeMethod('cancelRestart');
    } catch (e) {
      debugPrint('[bg] cancelRestart failed: $e');
    }
  }

  /// إلغاء JobScheduler watchdog.
  static Future<void> cancelJobWatchdog() async {
    if (kIsWeb || !Platform.isAndroid) return;
    try {
      await _channel.invokeMethod('cancelJobWatchdog');
    } catch (e) {
      debugPrint('[bg] cancelJobWatchdog failed: $e');
    }
  }

  /// فتح إعدادات التطبيق العامة.
  static Future<void> openAppSettings() async {
    if (kIsWeb || !Platform.isAndroid) return;
    try {
      await _channel.invokeMethod('openAppSettings');
    } catch (e) {
      debugPrint('[bg] openAppSettings failed: $e');
    }
  }

  /// فتح إعدادات Always-On VPN.
  static Future<void> openAlwaysOnSettings() async {
    if (kIsWeb || !Platform.isAndroid) return;
    try {
      await _channel.invokeMethod('openAlwaysOnSettings');
    } catch (e) {
      debugPrint('[bg] openAlwaysOnSettings failed: $e');
    }
  }
}
