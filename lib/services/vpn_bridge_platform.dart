import 'dart:io' show Platform;

import 'package:flutter/foundation.dart' show visibleForTesting;

import 'vpn_bridge.dart';
import 'vpn_bridge_android.dart';
import 'vpn_bridge_desktop.dart';
import 'vpn_bridge_stub.dart';

VpnBridge? _instance;

/// ينشئ الـ VpnBridge المناسب للمنصات التي تدعم dart:io.
/// singleton — نفس الكائن يُعاد في كل استدعاء (hot reload friendly).
VpnBridge createVpnBridge() {
  if (_instance != null) return _instance!;

  if (Platform.isAndroid) {
    _instance = VpnBridgeAndroid();
  } else if (Platform.isWindows ||
      Platform.isLinux ||
      Platform.isMacOS) {
    // ✅ سطح المكتب الحقيقي — يدعم Windows + Linux + macOS
    _instance = VpnBridgeDesktop();
  } else if (Platform.isIOS) {
    // iOS: يحتاج NetworkExtension — لاحقاً
    _instance = VpnBridgeStub();
  } else {
    // Fuchsia أو أي منصة أخرى غير معروفة
    _instance = VpnBridgeStub();
  }
  return _instance!;
}

/// للاختبارات فقط — يعيد تعيين الـ singleton.
@visibleForTesting
void resetVpnBridgeForTesting() {
  _instance?.dispose();
  _instance = null;
}
