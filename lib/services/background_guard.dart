import 'package:permission_handler/permission_handler.dart';
import 'native_bridge.dart';

class BackgroundGuard {
  /// يطلب كل الصلاحيات الحرجة للبقاء حياً
  static Future<void> requestCriticalPermissions() async {
    // 1. الإشعارات (Android 13+)
    if (!await Permission.notification.isGranted) {
      await Permission.notification.request();
    }

    // 2. استثناء البطارية
    if (!await NativeBridge.isBatteryOptimizationIgnored()) {
      await Permission.ignoreBatteryOptimizations.request();
    }

    // 3. إذا لم يُمنح، افتح الإعدادات مباشرة
    if (!await NativeBridge.isBatteryOptimizationIgnored()) {
      await NativeBridge.requestIgnoreBatteryOptimization();
    }
  }

  static Future<void> requestIgnoreBatteryOptimization() async {
    await Permission.ignoreBatteryOptimizations.request();
    if (!await NativeBridge.isBatteryOptimizationIgnored()) {
      await NativeBridge.requestIgnoreBatteryOptimization();
    }
  }

  static Future<void> openAutoStartSettings() async {
    await NativeBridge.openAutoStartSettings();
  }

  static Future<void> openAppSettings() async {
    await NativeBridge.openAppSettings();
  }
}
