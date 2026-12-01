import 'dart:async' show Completer;
import 'dart:io' show Platform, exit;

import 'package:flutter/foundation.dart' show kIsWeb, debugPrint;
import 'package:flutter/material.dart';
import 'package:provider/provider.dart';

import 'app.dart';
import 'controllers/vpn_controller.dart';
import 'models/vpn_state.dart';
import 'services/vpn_bridge.dart';
import 'services/vpn_bridge_factory.dart';
import 'services/windows_elevation.dart';
import 'services/background_bootstrap.dart';
import 'desktop/desktop_manager.dart';

// =============================================================================
// Globals
// =============================================================================

late VpnController _controller;
final _desktop = DesktopManager();

// =============================================================================
// main()
// =============================================================================

void main(List<String> args) async {
  WidgetsFlutterBinding.ensureInitialized();

  debugPrint('[main] >>> START args=$args');
  if (!kIsWeb) {
    debugPrint('[main] resolvedExecutable=${Platform.resolvedExecutable}');
  }

  // ✅ 1. تهيئة العمل في الخلفية على Android فقط
  //    (صلاحيات + JobScheduler + auto_start + إلغاء إعادة تشغيل معلقة)
  //    محمية بـ try/catch + timeout حتى لا تُسقط التطبيق إن فشلت.
  //    ⚠️ لا تُستدعى على Windows/Linux/macOS/Web.
  if (!kIsWeb && Platform.isAndroid) {
    debugPrint('[main] >>> before BackgroundBootstrap');
    try {
      await BackgroundBootstrap.initialize()
          .timeout(const Duration(seconds: 10));
      debugPrint('[main] BackgroundBootstrap initialized');
    } catch (e, st) {
      debugPrint('[main] BackgroundBootstrap.initialize failed: $e\n$st');
      // لا نُسقط التطبيق — نكمل بدونه
    }
    debugPrint('[main] >>> after BackgroundBootstrap');
  }

  // ✅ 2. على Android — تحقق من إعفاء البطارية واطلبه إذا لزم
  if (!kIsWeb && Platform.isAndroid) {
    try {
      final ignored =
          await BackgroundBootstrap.isBatteryOptimizationIgnored();
      if (!ignored) {
        debugPrint('[main] battery optimization NOT ignored — requesting');
        await BackgroundBootstrap.requestIgnoreBatteryOptimization();
      } else {
        debugPrint('[main] battery optimization already ignored ✅');
      }
    } catch (e) {
      debugPrint('[main] battery optimization check failed: $e');
    }
  }

  final isDesktop = !kIsWeb &&
      (Platform.isWindows || Platform.isLinux || Platform.isMacOS);

  debugPrint('[main] >>> isDesktop=$isDesktop '
      'tun=${args.contains("--tun")} '
      'elevated=${args.contains("--elevated")}');

  // ── 1. وضع Tunnel: لا UI، لا Tray ───────────────────────────────────────
  if (isDesktop && args.contains('--tun')) {
    await _runTunnelMode();
    return;
  }

  // ── 2. Windows: elevation قبل أي شيء آخر ────────────────────────────────
  //    ⚠️ تخطَّ الفحص تماماً إذا كنا العملية المرفوعة (--elevated) لتجنب
  //    حلقة elevation لا نهائية.
  if (!kIsWeb && Platform.isWindows && !args.contains('--elevated')) {
    debugPrint('[main] >>> before elevation check');
    bool admin = false;
    try {
      admin = await WindowsElevation.isAdmin()
          .timeout(const Duration(seconds: 8));
    } catch (e) {
      debugPrint('[main] isAdmin check failed: $e — assuming false');
    }
    debugPrint('[main] >>> after elevation check, admin=$admin');

    if (!admin) {
      final elevated = await WindowsElevation.requestElevationAndExit();
      if (!elevated) {
        debugPrint('[main] elevation request failed — showing error UI');
        runApp(const _ElevationRequiredApp());
        return;
      }
      // العملية الأصلية خرجت داخل requestElevationAndExit عبر exit(0)
      return;
    }
  } else if (!kIsWeb && Platform.isWindows) {
    debugPrint('[main] running as elevated process — skipping admin check');
  }

  // ── 3. إنشاء الجسر ──────────────────────────────────────────────────────
  debugPrint('[main] >>> before createVpnBridge');
  final VpnBridge bridge = createVpnBridge();
  debugPrint('[main] >>> before bridge.init');
  try {
    await bridge.init().timeout(const Duration(seconds: 15));
    debugPrint('[main] >>> after bridge.init');
  } catch (e, st) {
    debugPrint('[main] bridge.init failed: $e\n$st');
    runApp(_BootstrapErrorApp(
      message: e.toString(),
      stack: st.toString(),
    ));
    return;
  }

  // ── 4. VpnController ────────────────────────────────────────────────────
  _controller = VpnController(bridge);
  debugPrint('[main] >>> controller ready');

  // ── 5. سطح المكتب: غلاف MethodChannel (C++ يدير النافذة/الشريط) ─────────
  //    ⚠️ لا ننتظر initialize قبل runApp — قد يحجب النافذة.
  if (isDesktop) {
    debugPrint('[main] >>> desktop.initialize (fire-and-forget)');
    _desktop.initialize(
      onQuit: () async {
        debugPrint('[main] onQuit → disconnecting VPN');
        try {
          await _controller.disconnect();
        } catch (e) {
          debugPrint('[main] disconnect on quit failed: $e');
        }
        try {
          await _desktop.dispose();
        } catch (e) {
          debugPrint('[main] desktop dispose on quit failed: $e');
        }
        // لا exit هنا — C++ يتولى الإنهاء
      },
      onShow: () {
        debugPrint('[main] window shown from tray');
      },
      onToggleVpn: () async {
        debugPrint('[main] toggle VPN from tray');
        try {
          if (_controller.state.status == VpnStatus.connected) {
            await _controller.disconnect();
          } else {
            await _controller.connectLastConfig();
          }
        } catch (e) {
          debugPrint('[main] toggle from tray failed: $e');
        }
      },
    ).then((_) {
      // ✅ مزامنة حالة VPN مع C++ (اختياري — C++ يحدّث تلقائياً)
      _controller.addListener(_syncTrayWithVpn);
      _syncTrayWithVpn();
      debugPrint('[main] >>> desktop.initialize done');
    }).catchError((e, st) {
      debugPrint('[main] DesktopManager init failed: $e\n$st');
    });
  }

  // ── 6. تشغيل التطبيق ────────────────────────────────────────────────────
  debugPrint('[main] >>> before runApp');
  runApp(
    MultiProvider(
      providers: [
        Provider<VpnBridge>.value(value: bridge),
        ChangeNotifierProvider<VpnController>.value(value: _controller),
      ],
      child: const MyVpnApp(),
    ),
  );
  debugPrint('[main] >>> after runApp');
}

// =============================================================================
// _runTunnelMode — وضع خلفية بحت (--tun)
// =============================================================================

Future<void> _runTunnelMode() async {
  debugPrint('[tunnel] starting background tunnel mode');

  final VpnBridge bridge = createVpnBridge();

  try {
    await bridge.init().timeout(const Duration(seconds: 15));
    debugPrint('[tunnel] bridge initialized — staying alive');
  } catch (e, st) {
    debugPrint('[tunnel] bridge init failed: $e\n$st');
    exit(1);
  }

  // ابقَ حياً — C++ message loop يحافظ على العملية
  await Completer<void>().future;
}

// =============================================================================
// _syncTrayWithVpn — no-op فعلياً (C++ يحدّث SystemTray)
// =============================================================================

void _syncTrayWithVpn() {
  if (kIsWeb) return;
  if (!(Platform.isWindows || Platform.isLinux || Platform.isMacOS)) return;

  final connected = _controller.state.status == VpnStatus.connected;
  _desktop.updateVpnState(connected: connected);
}

// =============================================================================
// _ElevationRequiredApp
// =============================================================================

class _ElevationRequiredApp extends StatelessWidget {
  const _ElevationRequiredApp();

  @override
  Widget build(BuildContext context) {
    return MaterialApp(
      debugShowCheckedModeBanner: false,
      theme: ThemeData(
        useMaterial3: true,
        colorSchemeSeed: const Color(0xFFF59E0B),
        brightness: Brightness.dark,
      ),
      home: Scaffold(
        body: Center(
          child: Padding(
            padding: const EdgeInsets.all(32),
            child: Column(
              mainAxisSize: MainAxisSize.min,
              children: [
                const Icon(Icons.admin_panel_settings,
                    size: 72, color: Colors.amber),
                const SizedBox(height: 20),
                const Text(
                  'صلاحيات المسؤول مطلوبة',
                  style:
                      TextStyle(fontSize: 22, fontWeight: FontWeight.bold),
                ),
                const SizedBox(height: 12),
                const Text(
                  'لتشغيل VPN على Windows، يحتاج التطبيق إلى صلاحيات مسؤول.\n\n'
                  'أغلق التطبيق ثم شغّله بزر الفأرة الأيمن → "Run as administrator"،\n'
                  'أو اضغط الزر أدناه لرفع الصلاحيات الآن.',
                  textAlign: TextAlign.center,
                  style: TextStyle(color: Colors.white70, height: 1.6),
                ),
                const SizedBox(height: 24),
                FilledButton.icon(
                  icon: const Icon(Icons.lock_open),
                  label: const Text('رفع الصلاحيات والمحاولة مجدداً'),
                  onPressed: () async {
                    await WindowsElevation.requestElevationAndExit();
                  },
                ),
                const SizedBox(height: 12),
                TextButton(
                  onPressed: () => exit(0),
                  child: const Text('إغلاق التطبيق'),
                ),
              ],
            ),
          ),
        ),
      ),
    );
  }
}

// =============================================================================
// _BootstrapErrorApp
// =============================================================================

class _BootstrapErrorApp extends StatelessWidget {
  final String message;
  final String stack;
  const _BootstrapErrorApp({required this.message, required this.stack});

  @override
  Widget build(BuildContext context) {
    return MaterialApp(
      debugShowCheckedModeBanner: false,
      theme: ThemeData(
        useMaterial3: true,
        colorSchemeSeed: const Color(0xFFEF4444),
        brightness: Brightness.dark,
      ),
      home: Scaffold(
        body: Padding(
          padding: const EdgeInsets.all(24),
          child: Column(
            crossAxisAlignment: CrossAxisAlignment.start,
            children: [
              const Text(
                'فشل بدء التشغيل',
                style:
                    TextStyle(fontSize: 22, fontWeight: FontWeight.bold),
              ),
              const SizedBox(height: 12),
              Text(message, style: const TextStyle(color: Colors.redAccent)),
              const SizedBox(height: 12),
              Expanded(
                child: SingleChildScrollView(
                  child: Text(
                    stack,
                    style: const TextStyle(
                      fontSize: 11,
                      fontFamily: 'monospace',
                      color: Colors.white70,
                    ),
                  ),
                ),
              ),
            ],
          ),
        ),
      ),
    );
  }
}
