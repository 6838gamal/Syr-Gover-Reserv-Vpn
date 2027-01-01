import 'dart:async';

import 'package:flutter/foundation.dart' show ChangeNotifier, debugPrint;
import 'package:flutter/services.dart' show PlatformException;

import '../models/vpn_config.dart';
import '../models/vpn_log.dart';
import '../models/vpn_state.dart';
import '../services/config_store.dart';
import '../services/network_identity.dart';
import '../services/session_persister.dart';
import '../services/vpn_bridge.dart';
import '../models/link_health.dart';

class VpnController extends ChangeNotifier {
  final VpnBridge bridge;
  final ConfigStore store = ConfigStore();
  final SessionPersister _session = SessionPersister();

  StreamSubscription<VpnState>? _stateSub;
  StreamSubscription<LinkHealth>? _healthSub;
  StreamSubscription<String?>? _networkSub;
  Timer? _networkWatchdog;

  LinkHealth _linkHealth = LinkHealth.unknown;
  LinkHealth get linkHealth => _linkHealth;
  bool get isNetworkUntrusted => _linkHealth == LinkHealth.down;

  int _consecutiveFails = 0;
  static const _failsBeforeDown = 3;

  DateTime? _outageStart;
  DateTime? _lastKickAt;
  DateTime? _lastNetworkChangeAt;
  String? _lastNetworkKey;

  static const _minKickInterval = Duration(seconds: 90);
  static const _restartAfterOutage = Duration(seconds: 60);
  static const _watchdogInterval = Duration(seconds: 30);
  static const _minNetworkChangeInterval = Duration(seconds: 30);

  bool _autoReconnectEnabled = true;
  bool get autoReconnectEnabled => _autoReconnectEnabled;
  set autoReconnectEnabled(bool v) {
    _autoReconnectEnabled = v;
    log('إعادة الاتصال التلقائي = $v');
    notifyListeners();
  }

  bool _killSwitchEnabled = true;
  bool get killSwitchEnabled => _killSwitchEnabled;
  set killSwitchEnabled(bool v) {
    _killSwitchEnabled = v;
    log('حجب الشبكة = $v');
    final shouldBlock = v && _linkHealth == LinkHealth.down;
    _syncKillSwitch(shouldBlock);
    notifyListeners();
  }

  VpnStatus? _lastLoggedStatus;

  Future<void> _opChain = Future.value();
  Future<T> _serialize<T>(Future<T> Function() op) {
    final prev = _opChain;
    final completer = Completer<T>();
    _opChain = prev.then((_) async {
      try {
        completer.complete(await op());
      } catch (e, st) {
        completer.completeError(e, st);
      }
    });
    return completer.future;
  }

  final List<VpnLog> _logs = [];
  List<VpnLog> get logs => List.unmodifiable(_logs);

  VpnController(this.bridge) {
    _stateSub = bridge.stateStream.listen(_onStateChanged);
    _healthSub = bridge.healthStream.listen(_applyHealthFromStream);
    _networkSub = NetworkIdentity.watch().listen(_onNetworkIdentityChanged);
    _startNetworkWatchdog();
    _bootstrap();
  }

  // ===========================================================================
  // Bootstrap
  // ===========================================================================

  Future<void> _bootstrap() async {
    log('تم تهيئة التطبيق');
    await restoreSession();
  }

  Future<void> restoreSession() async {
    final saved = await _session.load();
    final s = state;

    if (s.status != VpnStatus.connected) {
      if (saved != null) {
        await _session.clear();
      }
      return;
    }

    if (saved == null) {
      await _session.save(
        since: DateTime.now(),
        configName: s.activeConfigName ?? 'unknown',
      );
      notifyListeners();
      return;
    }

    notifyListeners();
  }

  Future<void> refreshState() async {
    final before = state;
    await bridge.refreshState();
    final after = state;

    final changed = before.status != after.status ||
        before.connectedSince != after.connectedSince ||
        before.activeConfigName != after.activeConfigName ||
        before.errorMessage != after.errorMessage;

    if (changed) {
      log('الحالة: ${_statusLabel(after.status)}');
      await restoreSession();
    }
  }

  // ===========================================================================
  // السجلات — ✅ تصفية الرسائل التقنية
  // ===========================================================================

  void log(String message, {LogLevel level = LogLevel.info}) {
    // ✅ لا تسجّل رسائل تقنية طويلة
    final lower = message.toLowerCase();
    if (lower.contains('sc query') ||
        lower.contains('sc queryex') ||
        lower.contains('service_name') ||
        lower.contains('wireguardtunnel$')) {
      return;
    }

    _logs.add(VpnLog(message, level: level));
    if (_logs.length > 500) _logs.removeAt(0);
    debugPrint('[VPN] $message');
    notifyListeners();
  }

  void clearLogs() {
    _logs.clear();
    notifyListeners();
  }

  VpnState get state => bridge.currentState;

  String _statusLabel(VpnStatus s) {
    return switch (s) {
      VpnStatus.connected => 'متصل',
      VpnStatus.connecting => 'جارٍ الاتصال',
      VpnStatus.disconnecting => 'جارٍ القطع',
      VpnStatus.disconnected => 'غير متصل',
      VpnStatus.error => 'خطأ',
    };
  }

  // ===========================================================================
  // أحداث الحالة
  // ===========================================================================

  void _onStateChanged(VpnState s) {
    if (_lastLoggedStatus != s.status || s.errorMessage != null) {
      log('الحالة: ${_statusLabel(s.status)}'
          '${s.errorMessage != null ? " — ${s.errorMessage}" : ""}');
      _lastLoggedStatus = s.status;
    }

    if (s.status == VpnStatus.connected) {
      if (_linkHealth == LinkHealth.unknown) {
        _linkHealth = LinkHealth.good;
      }
      _persistSession();
    } else if (s.status == VpnStatus.disconnected ||
        s.status == VpnStatus.error) {
      _resetHealth();
    }

    notifyListeners();
  }

  Future<void> _persistSession() async {
    final s = state;
    if (s.status != VpnStatus.connected) return;
    final since = s.connectedSince ?? DateTime.now();
    final name = s.activeConfigName ?? 'unknown';
    await _session.save(since: since, configName: name);
  }

  // ===========================================================================
  // تغيّر هوية الشبكة
  // ===========================================================================

  void _onNetworkIdentityChanged(String? key) {
    if (key == null || key == _lastNetworkKey) return;
    final prev = _lastNetworkKey;
    _lastNetworkKey = key;
    log('تغيّرت الشبكة');

    if (!_autoReconnectEnabled) return;
    if (state.status != VpnStatus.connected) return;

    final now = DateTime.now();
    if (_lastNetworkChangeAt != null &&
        now.difference(_lastNetworkChangeAt!) < _minNetworkChangeInterval) {
      return;
    }
    _lastNetworkChangeAt = now;

    unawaited(_safeKick());
    _applyHealth(LinkHealth.suspect);
  }

  // ===========================================================================
  // Watchdog
  // ===========================================================================

  void _startNetworkWatchdog() {
    _networkWatchdog?.cancel();
    _networkWatchdog = Timer.periodic(_watchdogInterval, (_) async {
      await _serialize(_tickWatchdog);
    });
  }

  Future<void> _tickWatchdog() async {
    if (!_autoReconnectEnabled) return;

    if (state.status != VpnStatus.connected) {
      _resetHealth();
      return;
    }

    if (_linkHealth == LinkHealth.good) {
      final key = await NetworkIdentity.currentKey();
      if (key != null && key != _lastNetworkKey) {
        _lastNetworkKey = key;
      }
      return;
    }

    LinkHealth h;
    try {
      h = await bridge.probeHealth();
    } catch (e) {
      h = LinkHealth.suspect;
    }

    final key = await NetworkIdentity.currentKey();
    if (key != null && key != _lastNetworkKey) {
      _lastNetworkKey = key;
    }

    _applyHealth(h);
  }

  void _applyHealthFromStream(LinkHealth h) {
    _applyHealth(h, fromStream: true);
  }

  void _applyHealth(LinkHealth h, {bool fromStream = false}) {
    final now = DateTime.now();

    switch (h) {
      case LinkHealth.down:
        if (!fromStream) _consecutiveFails++;
        final enough = fromStream || _consecutiveFails >= _failsBeforeDown;

        if (enough && _linkHealth != LinkHealth.down) {
          _linkHealth = LinkHealth.down;
          _outageStart = now;
          log('انقطاع الاتصال');
          _syncKillSwitch(true);
          notifyListeners();
        }

      case LinkHealth.suspect:
        if (!fromStream) _consecutiveFails++;
        if (_linkHealth == LinkHealth.good) {
          _linkHealth = LinkHealth.suspect;
          log('الاتصال غير مستقر');
          notifyListeners();
        }

      case LinkHealth.good:
        _consecutiveFails = 0;
        if (_linkHealth == LinkHealth.down) {
          final outage = _outageStart != null
              ? now.difference(_outageStart!)
              : Duration.zero;
          _outageStart = null;
          _linkHealth = LinkHealth.good;
          _syncKillSwitch(false);

          if (outage >= _restartAfterOutage && _canKick()) {
            _lastKickAt = now;
            log('إعادة الاتصال بعد انقطاع');
            unawaited(_safeKick());
          } else {
            log('عاد الاتصال');
          }
          notifyListeners();
        } else if (_linkHealth != LinkHealth.good) {
          _linkHealth = LinkHealth.good;
          notifyListeners();
        }

      case LinkHealth.unknown:
        break;
    }
  }

  Future<void> _safeKick() async {
    try {
      await bridge.onNetworkChanged(networkKey: _lastNetworkKey);
    } catch (e) {
      log('تعذّر إعادة الاتصال', level: LogLevel.error);
    }
  }

  Future<void> _syncKillSwitch(bool on) async {
    if (!_killSwitchEnabled && on) return;
    try {
      await bridge.setKillSwitch(on);
    } catch (e) {
      log('تعذّر ضبط حجب الشبكة', level: LogLevel.error);
    }
  }

  void _resetHealth() {
    final wasDown = _linkHealth == LinkHealth.down;
    if (_consecutiveFails != 0 ||
        _linkHealth == LinkHealth.down ||
        _linkHealth == LinkHealth.suspect) {
      _consecutiveFails = 0;
      _linkHealth = LinkHealth.good;
      _outageStart = null;
      notifyListeners();
    }
    if (wasDown) {
      unawaited(_syncKillSwitch(false));
    }
  }

  bool _canKick() {
    if (_lastKickAt == null) return true;
    return DateTime.now().difference(_lastKickAt!) >= _minKickInterval;
  }

  // ===========================================================================
  // الاتصال / الفصل
  // ===========================================================================

  Future<bool> connect(VpnConfig config) {
    return _serialize(() => _doConnect(config));
  }

  Future<bool> connectLastConfig() {
    return _serialize(() async {
      log('إعادة الاتصال بآخر إعداد');
      try {
        final cfg = await bridge.configFromLastSaved();
        return await _doConnect(cfg);
      } on VpnException catch (e) {
        log('تعذّر إعادة الاتصال: ${e.message}', level: LogLevel.warn);
        return false;
      } catch (e) {
        log('تعذّر إعادة الاتصال', level: LogLevel.error);
        return false;
      }
    });
  }

  Future<bool> _doConnect(VpnConfig config) async {
    log('جارٍ الاتصال بـ ${config.name}');

    _resetHealth();
    _lastKickAt = null;
    _lastNetworkChangeAt = DateTime.now();
    _lastNetworkKey = await NetworkIdentity.currentKey();

    try {
      final notifOk = await bridge.requestNotificationPermission()
          .timeout(const Duration(seconds: 30));
    } catch (e) {
      // تجاهل
    }

    bool granted;
    try {
      granted = await bridge.requestPermission()
          .timeout(const Duration(seconds: 60));
    } catch (e) {
      log('تعذّر التحقق من الأدوات', level: LogLevel.error);
      return false;
    }
    if (!granted) {
      log('الأدوات المطلوبة غير متوفرة', level: LogLevel.warn);
      return false;
    }

    try {
      await bridge.connect(config).timeout(
        const Duration(seconds: 30),
        onTimeout: () {
          log('انتهت مهلة الاتصال', level: LogLevel.error);
          throw TimeoutException('connect timeout');
        },
      );
      _linkHealth = LinkHealth.good;
      log('تم الاتصال');
      return true;
    } on PlatformException catch (e) {
      log('فشل الاتصال: ${e.message}', level: LogLevel.error);
      _resetHealth();
      return false;
    } on TimeoutException {
      _resetHealth();
      return false;
    } catch (e) {
      log('تعذّر الاتصال', level: LogLevel.error);
      _resetHealth();
      return false;
    }
  }

  Future<void> disconnect() {
    return _serialize(() async {
      log('جارٍ قطع الاتصال');
      _resetHealth();
      try {
        await bridge.disconnect().timeout(const Duration(seconds: 10));
      } catch (e) {
        log('تعذّر قطع الاتصال', level: LogLevel.error);
      }
      await _session.clear();
      log('تم قطع الاتصال');
    });
  }

  // ===========================================================================
  // Dispose
  // ===========================================================================

  @override
  void dispose() {
    _networkWatchdog?.cancel();
    _networkSub?.cancel();
    _healthSub?.cancel();
    _stateSub?.cancel();
    super.dispose();
  }
}
