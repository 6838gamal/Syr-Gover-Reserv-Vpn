import 'package:flutter/services.dart';

class NativeBridge {
  static const _ch = MethodChannel('vpn/bridge');

  // ===== VPN =====
  static Future<bool> startVpn() async =>
      await _ch.invokeMethod<bool>('startVpn') ?? false;

  static Future<bool> stopVpn() async =>
      await _ch.invokeMethod<bool>('stopVpn') ?? false;

  static Future<bool> isVpnRunning() async =>
      await _ch.invokeMethod<bool>('isVpnRunning') ?? false;

  static Future<bool> isVpnPrepared() async =>
      await _ch.invokeMethod<bool>('isVpnPrepared') ?? false;

  // ===== البطارية =====
  static Future<bool> isBatteryOptimizationIgnored() async =>
      await _ch.invokeMethod<bool>('isBatteryOptimizationIgnored') ?? false;

  static Future<void> requestIgnoreBatteryOptimization() =>
      _ch.invokeMethod('requestIgnoreBatteryOptimization');

  static Future<void> openBatterySettings() =>
      _ch.invokeMethod('openBatterySettings');

  // ===== إعدادات =====
  static Future<void> openAppSettings() =>
      _ch.invokeMethod('openAppSettings');

  static Future<bool> openAutoStartSettings() async =>
      await _ch.invokeMethod<bool>('openAutoStartSettings') ?? false;

  // ===== جدولة =====
  static Future<void> scheduleRestart({int minutes = 15}) =>
      _ch.invokeMethod('scheduleRestart', {'minutes': minutes});

  static Future<void> scheduleJobWatchdog() =>
      // يستدعي من Kotlin: BootJobService.schedule() (عبر MainActivity)
      _ch.invokeMethod('scheduleJobWatchdog');

  // ===== Auto-start =====
  static Future<void> setAutoStart(bool enabled) =>
      _ch.invokeMethod('setAutoStart', {'enabled': enabled});

  static Future<bool> getAutoStart() async =>
      await _ch.invokeMethod<bool>('getAutoStart') ?? true;
}
