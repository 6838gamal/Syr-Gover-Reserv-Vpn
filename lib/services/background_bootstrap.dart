import 'dart:io' show Platform;

import 'package:flutter/foundation.dart' show kIsWeb, debugPrint;
import 'package:flutter/services.dart';
import 'package:permission_handler/permission_handler.dart';

/// يغلّف كل منطق العمل في الخلفية الخاص بـ Android.
/// لا يفعل شيئاً على المنصات الأخرى.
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

  /// واجهات للاستخدام من الواجهة (Settings screen).
  static Future<bool> openAutoStartSettings() async {
    if (kIsWeb || !Platform.isAndroid) return false;
    try {
      return await _channel.invokeMethod<bool>('openAutoStartSettings') ?? false;
    } catch (e) {
      debugPrint('[bg] openAutoStartSettings failed: $e');
      return false;
    }
  }

  static Future<void> requestIgnoreBatteryOptimization() async {
    if (kIsWeb || !Platform.isAndroid) return;
    try {
      await _channel.invokeMethod('requestIgnoreBatteryOptimization');
    } catch (e) {
      debugPrint('[bg] requestIgnoreBatteryOptimization failed: $e');
    }
  }

  static Future<bool> isBatteryOptimizationIgnored() async {
    if (kIsWeb || !Platform.isAndroid) return true;
    try {
      return await _channel.invokeMethod<bool>('isIgnoringBatteryOptimizations')
          ?? false;
    } catch (_) {
      return false;
    }
  }

  static Future<bool> isIgnoringBatteryOptimizations() async {
    if (kIsWeb || !Platform.isAndroid) return true;
    try {
      return await _channel.invokeMethod<bool>('isIgnoringBatteryOptimizations')
          ?? false;
    } catch (_) {
      return false;
    }
  }

  static Future<void> scheduleRestart({int minutes = 15}) async {
    if (kIsWeb || !Platform.isAndroid) return;
    try {
      await _channel.invokeMethod('scheduleRestart', {'minutes': minutes});
    } catch (e) {
      debugPrint('[bg] scheduleRestart failed: $e');
    }
  }
}
