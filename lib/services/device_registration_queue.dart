import 'dart:async';

import 'package:connectivity_plus/connectivity_plus.dart';
import 'package:shared_preferences/shared_preferences.dart';

import 'subscription_service.dart';

/// يدير إرسال معرّف الجهاز إلى الخادم مع:
/// - محاولة فورية عند أول تشغيل
/// - إعادة محاولة دورية كل 30 ثانية عند الفشل
/// - إرسال فوري عند عودة الاتصال (connectivity_plus)
/// - حفظ حالة "معلّق" في SharedPreferences لتفادي الإرسال المكرر
class DeviceRegistrationQueue {
  static const _pendingKey = 'device_registration_pending';
  static const _retryInterval = Duration(seconds: 30);

  final SubscriptionService _service;
  Timer? _retryTimer;
  StreamSubscription<List<ConnectivityResult>>? _connSub;
  bool _sending = false;
  String? _deviceId;

  DeviceRegistrationQueue(this._service);

  /// يبدأ المراقبة والإرسال. آمن للاستدعاء أكثر من مرة.
  Future<void> start(String deviceId) async {
    _deviceId = deviceId;
    final prefs = await SharedPreferences.getInstance();
    final pending = prefs.getBool(_pendingKey) ?? true;

    if (!pending) return; // تم الإرسال مسبقاً

    // محاولة فورية
    await _trySend();

    // إعادة محاولة دورية
    _retryTimer?.cancel();
    _retryTimer = Timer.periodic(_retryInterval, (_) async {
      final stillPending = prefs.getBool(_pendingKey) ?? false;
      if (!stillPending) {
        _retryTimer?.cancel();
        return;
      }
      await _trySend();
    });

    // الاستماع لعودة الاتصال
    _connSub?.cancel();
    _connSub = Connectivity().onConnectivityChanged.listen((results) async {
      final online = results.any((r) => r != ConnectivityResult.none);
      if (!online) return;
      final stillPending = prefs.getBool(_pendingKey) ?? false;
      if (stillPending) await _trySend();
    });
  }

  Future<void> _trySend() async {
    if (_sending) return;
    final deviceId = _deviceId;
    if (deviceId == null) return;

    _sending = true;
    try {
      final ok = await _service.registerDevice(deviceId);
      if (ok) {
        final prefs = await SharedPreferences.getInstance();
        await prefs.setBool(_pendingKey, false);
        _retryTimer?.cancel();
        _connSub?.cancel();
      }
    } finally {
      _sending = false;
    }
  }

  void dispose() {
    _retryTimer?.cancel();
    _connSub?.cancel();
  }
}
