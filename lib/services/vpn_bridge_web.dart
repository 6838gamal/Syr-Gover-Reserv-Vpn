import 'dart:async';

import '../models/vpn_config.dart';
import '../models/vpn_state.dart';
import 'vpn_bridge.dart';
import '../models/link_health.dart';

/// Web stub — VPN غير مدعوم على الويب.
///
/// كل الدوال تعيد قيماً آمنة (false / null / empty) بدون crash.
/// هذا الملف لا يُستورد على المنصات الأخرى بفضل conditional import
/// في `vpn_bridge_factory.dart`.
class VpnBridgeWeb implements VpnBridge {
  final _controller = StreamController<VpnState>.broadcast();

  VpnState _state = const VpnState(
    status: VpnStatus.disconnected,
    errorMessage: 'VPN غير مدعوم في المتصفح — هذه معاينة للواجهة فقط',
  );

  // ------------------------------------------------------------------
  // دورة الحياة
  // ------------------------------------------------------------------

  @override
  Future<void> init() async {
    _controller.add(_state);
  }

  @override
  Future<void> refreshState() async {
    _controller.add(_state);
  }

  // ------------------------------------------------------------------
  // الصلاحيات
  // ------------------------------------------------------------------

  @override
  Future<bool> requestPermission() async => false;

  @override
  Future<bool> requestNotificationPermission() async => false;

  // ------------------------------------------------------------------
  // الاتصال
  // ------------------------------------------------------------------

  @override
  Future<void> connect(VpnConfig config) async {
    _state = const VpnState(
      status: VpnStatus.error,
      errorMessage: 'VPN غير مدعوم في المتصفح',
    );
    _controller.add(_state);
  }

  @override
  Future<void> disconnect() async {
    _state = const VpnState(
      status: VpnStatus.disconnected,
      errorMessage: 'VPN غير مدعوم في المتصفح — هذه معاينة للواجهة فقط',
    );
    _controller.add(_state);
  }

  /// ✅ إعادة تشغيل النفق — غير مدعومة على الويب.
  ///
  /// نرمي VpnException بنفس أسلوب connectLastConfig
  /// حتى يعرف المستدعي أن العملية غير ممكنة (بدلاً من no-op صامت).
  @override
  Future<void> kick() async {
    throw VpnException(
      'VPN غير مدعوم في المتصفح',
      code: 'UNSUPPORTED_PLATFORM',
    );
  }

  // ✅ تنفيذ صريح — يضمن عدم الاعتماد على التنفيذ الافتراضي في الواجهة
  @override
  Future<void> connectLastConfig() async {
    throw VpnException(
      'VPN غير مدعوم في المتصفح',
      code: 'UNSUPPORTED_PLATFORM',
    );
  }

  @override
  Future<bool> isConnected() async => false;

  // ------------------------------------------------------------------
  // الشبكة
  // ------------------------------------------------------------------

  @override
  Future<void> onNetworkChanged({String? networkKey}) async {
    // لا شيء على الويب
  }

  // ------------------------------------------------------------------
  // صحة النفق
  // ------------------------------------------------------------------

  @override
  Future<LinkHealth> probeHealth() async => LinkHealth.down;

  @override
  Stream<LinkHealth> get healthStream => const Stream.empty();

  // ------------------------------------------------------------------
  // Kill Switch
  // ------------------------------------------------------------------

  @override
  Future<void> setKillSwitch(bool enabled) async {
    // لا شيء على الويب
  }

  @override
  Future<bool> isKillSwitchActive() async => false;

  // ------------------------------------------------------------------
  // Autostart / Always-on (Web — stubs)
  // ------------------------------------------------------------------

  @override
  Future<bool> getAutostart() async => false;

  @override
  Future<void> setAutostart(bool enabled) async {}

  @override
  Future<bool> openAlwaysOnSettings() async => false;

  @override
  Future<bool> requestBatteryOptimizationExemption() async => false;

  // ------------------------------------------------------------------
  // الحالة
  // ------------------------------------------------------------------

  @override
  Stream<VpnState> get stateStream => _controller.stream;

  @override
  VpnState get currentState => _state;

  // ------------------------------------------------------------------
  // سجل أخطاء الإشعارات — stubs
  // ------------------------------------------------------------------

  @override
  Future<String> getNotificationErrorLog() async => '';

  @override
  Future<bool> clearNotificationErrorLog() async => false;

  // ------------------------------------------------------------------
  // تحسين البطارية — stubs
  // ------------------------------------------------------------------

  @override
  Future<bool> isIgnoringBatteryOptimizations() async => false;

  // ------------------------------------------------------------------
  // إعدادات التطبيق — stubs
  // ------------------------------------------------------------------

  @override
  Future<bool> openAppSettings() async => false;

  // ------------------------------------------------------------------
  // إدارة الإعداد المحفوظ — stubs
  // ------------------------------------------------------------------

  @override
  Future<Map<String, dynamic>?> getLastConfig() async => null;

  // ✅ جديد — مطلوب لتطبيق VpnBridge
  @override
  Future<VpnConfig> configFromLastSaved() async {
    throw VpnException(
      'VPN غير مدعوم في المتصفح — لا توجد إعدادات محفوظة',
      code: 'UNSUPPORTED_PLATFORM',
    );
  }

  @override
  Future<void> clearLastConfig() async {}

  // ------------------------------------------------------------------
  // dispose
  // ------------------------------------------------------------------

  @override
  void dispose() {
    if (!_controller.isClosed) _controller.close();
  }
}

VpnBridge createVpnBridge() => VpnBridgeWeb();
