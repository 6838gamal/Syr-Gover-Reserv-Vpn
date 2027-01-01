import '../models/link_health.dart';
import '../models/vpn_config.dart';
import '../models/vpn_state.dart';

class VpnException implements Exception {
  final String message;
  final String? code;
  VpnException(this.message, {this.code});

  @override
  String toString() => 'VpnException($code): $message';
}

abstract class VpnBridge {
  // ── دورة الحياة ─────────────────────────────────────────────
  Future<void> init();
  void dispose();

  // ── الصلاحيات ───────────────────────────────────────────────
  Future<bool> requestPermission();
  Future<bool> requestNotificationPermission() async => true;

  // ── الاتصال ─────────────────────────────────────────────────
  Future<void> connect(VpnConfig config);
  Future<void> disconnect();

  /// ✅ إعادة تشغيل النفق (kick).
  Future<void> kick() async {
    throw UnimplementedError('kick() not implemented in this bridge');
  }

  /// ✅ إعادة الاتصال بآخر إعدادات محفوظة.
  Future<void> connectLastConfig() async {
    final cfg = await configFromLastSaved();
    await connect(cfg);
  }

  /// ✅ يحوّل آخر إعدادات محفوظة (getLastConfig) إلى VpnConfig.
  Future<VpnConfig> configFromLastSaved() async {
    throw VpnException(
      'configFromLastSaved غير مطبّقة في هذا الجسر',
      code: 'NOT_IMPLEMENTED',
    );
  }

  // ── الحالة ──────────────────────────────────────────────────
  Stream<VpnState> get stateStream;
  VpnState get currentState;
  Future<void> refreshState() async {}

  /// هل النفق "مفتوح" من منظور النظام؟
  Future<bool> isConnected();

  // ── صحة النفق ───────────────────────────────────────────────
  Future<LinkHealth> probeHealth() async =>
      (await isConnected()) ? LinkHealth.good : LinkHealth.down;

  Stream<LinkHealth> get healthStream => const Stream.empty();

  // ── تغيّر الشبكة ────────────────────────────────────────────
  Future<void> onNetworkChanged({String? networkKey}) async {}

  // ── Kill Switch ─────────────────────────────────────────────
  Future<void> setKillSwitch(bool enabled) async {}
  Future<bool> isKillSwitchActive() async => false;

  // ── Autostart / Always-on (Android فقط) ─────────────────────
  Future<bool> getAutostart() async => false;
  Future<void> setAutostart(bool enabled) async {}
  Future<bool> openAlwaysOnSettings() async => false;
  Future<bool> requestBatteryOptimizationExemption() async => false;

  // ── إضافات ──────────────────────────────────────────────────
  Future<String> getNotificationErrorLog() async => '';
  Future<bool> clearNotificationErrorLog() async => false;
  Future<bool> isIgnoringBatteryOptimizations() async => false;
  Future<bool> openAppSettings() async => false;

  Future<Map<String, dynamic>?> getLastConfig() async => null;
  Future<void> clearLastConfig() async {}

  // ── Selected config (لا يُمسح عند disconnect) ───────────────

  /// ✅ حفظ الإعداد المحدد حاليًا (يُستخدم لـ Always-on / إعادة التشغيل).
  ///
  /// العقد:
  /// - يُحفظ بشكل دائم (لا يُمسح عند [disconnect]).
  /// - يُستخدم كاحتياطي في `attemptAutoReconnect` و`BootReceiver`.
  /// - idempotent: حفظ نفس الإعداد مرتين = لا شيء.
  ///
  /// التنفيذ الافتراضي: no-op (للجسور التي لا تدعمه).
  Future<void> saveSelectedConfig(VpnConfig config) async {}

  /// قراءة الإعداد المحدد حاليًا (إن وُجد).
  Future<VpnConfig?> getSelectedConfig() async => null;

  /// مسح الإعداد المحدد.
  Future<void> clearSelectedConfig() async {}
}
