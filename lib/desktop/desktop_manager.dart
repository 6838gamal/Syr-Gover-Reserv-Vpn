import 'dart:io';

import 'package:flutter/foundation.dart';
import 'package:flutter/services.dart';

/// نوع callback غير متزامن يُنتظر فعلياً.
typedef AsyncVoidCallback = Future<void> Function();

/// غلاف رفيع حول MethodChannel `com.defyx.vpn`.
///
/// C++ هو المسؤول عن:
///   - النافذة (Create/Show/Hide/Close)
///   - System Tray (كل الـ 16 action)
///   - تحديث الأيقونة عند تغير حالة VPN
///
/// Dart مسؤول عن:
///   - الاستماع لأوامر C++ (requestQuit, showWindow, toggleVpn)
///   - إرسال حالة VPN لـ C++ (updateVpnState) — اختياري
class DesktopManager {
  static final DesktopManager _instance = DesktopManager._internal();
  factory DesktopManager() => _instance;
  DesktopManager._internal();

  static const _channel = MethodChannel('com.defyx.vpn');

  bool _initialized = false;

  // ── Callbacks من main.dart ──────────────────────────────────
  AsyncVoidCallback? onQuitRequested;
  VoidCallback? onShowRequested;
  VoidCallback? onToggleVpnRequested;

  bool get _isDesktop =>
      !kIsWeb && (Platform.isWindows || Platform.isLinux || Platform.isMacOS);

  // ==================================================================
  // initialize
  // ==================================================================

  Future<void> initialize({
    required AsyncVoidCallback onQuit,
    required VoidCallback onShow,
    required VoidCallback onToggleVpn,
  }) async {
    if (!_isDesktop) return;
    if (_initialized) {
      debugPrint('[DesktopManager] already initialized');
      return;
    }

    onQuitRequested = onQuit;
    onShowRequested = onShow;
    onToggleVpnRequested = onToggleVpn;

    // ✅ سجّل المستمع لأوامر C++
    _channel.setMethodCallHandler(_handleMethodCall);

    _initialized = true;
    debugPrint('[DesktopManager] initialized on ${Platform.operatingSystem}');
  }

  // ==================================================================
  // MethodChannel handler
  // ==================================================================

  Future<dynamic> _handleMethodCall(MethodCall call) async {
    switch (call.method) {
      case 'requestQuit':
        debugPrint('[DesktopManager] requestQuit from C++');
        try {
          await onQuitRequested?.call();
        } catch (e) {
          debugPrint('[DesktopManager] onQuit error: $e');
        }
        // أبلغ C++ أن التنظيف اكتمل
        try {
          await _channel.invokeMethod('quitAck');
        } catch (_) {}
        break;

      case 'showWindow':
        debugPrint('[DesktopManager] showWindow from C++');
        onShowRequested?.call();
        break;

      case 'toggleVpn':
        debugPrint('[DesktopManager] toggleVpn from C++');
        onToggleVpnRequested?.call();
        break;

      default:
        debugPrint('[DesktopManager] unknown method: ${call.method}');
    }
    return null;
  }

  // ==================================================================
  // updateVpnState — no-op (C++ يتولى SystemTray)
  // ==================================================================

  /// C++ يحدّث SystemTray تلقائياً عبر `ProgressHandler` في
  /// `vpn_channel_handler.cpp`. هذه الدالة متبقية للتوافق مع main.dart.
  Future<void> updateVpnState({required bool connected}) async {
    // no-op
  }

  // ==================================================================
  // dispose
  // ==================================================================

  Future<void> dispose() async {
    if (!_isDesktop) return;
    _channel.setMethodCallHandler(null);
    _initialized = false;
  }
}
