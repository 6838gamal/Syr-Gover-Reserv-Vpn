import 'dart:io';

import 'package:flutter/foundation.dart';
import 'package:flutter/material.dart';
import 'package:launch_at_startup/launch_at_startup.dart';
import 'package:tray_manager/tray_manager.dart';
import 'package:window_manager/window_manager.dart';

/// مدير سطح المكتب: System Tray + Hide on Close + Launch at Startup.
///
/// المسؤوليات:
/// - اعتراض زر الإغلاق (X) → إخفاء النافذة بدلاً من إنهاء العملية.
/// - أيقونة في شريط النظام مع قائمة (فتح / اتصال-قطع / خروج كامل).
/// - إخفاء/إظهار النافذة من شريط النظام.
/// - بدء تلقائي عند تسجيل الدخول (اختياري).
/// - استدعاء الـ callbacks المقدمة من main.dart عند الأحداث.
///
/// ملاحظة: هذا الملف لا يعمل على Android/iOS/Web — يُستدعى فقط
/// عندما تكون المنصة Windows/Linux/macOS.
class DesktopManager with TrayListener, WindowListener {
  static final DesktopManager _instance = DesktopManager._internal();
  factory DesktopManager() => _instance;
  DesktopManager._internal();

  bool _initialized = false;
  bool _quitting = false;

  // ── Callbacks من main.dart ──────────────────────────────────
  VoidCallback? onQuitRequested;
  VoidCallback? onShowRequested;
  VoidCallback? onToggleVpnRequested;

  // ── حالة VPN لعرضها في القائمة (اختياري) ────────────────────
  bool _vpnConnected = false;

  bool get _isDesktop =>
      !kIsWeb && (Platform.isWindows || Platform.isLinux || Platform.isMacOS);

  // ==================================================================
  // initialize
  // ==================================================================

  /// يُستدعى مرة واحدة في main() قبل runApp.
  ///
  /// [onQuit]         — عند اختيار "خروج كامل" من الشريط.
  /// [onShow]         — عند إظهار النافذة من الشريط.
  /// [onToggleVpn]    — عند اختيار "اتصال / قطع".
  Future<void> initialize({
    required VoidCallback onQuit,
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

    // 1. تهيئة window_manager
    await windowManager.ensureInitialized();

    const windowOptions = WindowOptions(
      size: Size(900, 650),
      minimumSize: Size(600, 450),
      center: true,
      title: 'My VPN',
      backgroundColor: Colors.transparent,
      skipTaskbar: false,
      titleBarStyle: TitleBarStyle.normal,
    );

    await windowManager.waitUntilReadyToShow(windowOptions, () async {
      await windowManager.show();
      await windowManager.focus();
    });

    // 2. تسجيل المستمعين
    windowManager.addListener(this);
    trayManager.addListener(this);

    // 3. اعتراض زر الإغلاق → إخفاء بدلاً من إنهاء
    await windowManager.setPreventClose(true);

    // 4. إعداد شريط النظام
    try {
      await _setupTray();
    } catch (e, st) {
      debugPrint('[DesktopManager] tray setup failed: $e\n$st');
      // لا نُفشل التطبيق — يعمل بدون tray
    }

    // 5. إعداد بدء التشغيل التلقائي (لا يُفعَّل تلقائياً)
    try {
      await _setupLaunchAtStartup();
    } catch (e) {
      debugPrint('[DesktopManager] launchAtStartup setup failed: $e');
    }

    _initialized = true;
    debugPrint('[DesktopManager] initialized on ${Platform.operatingSystem}');
  }

  // ==================================================================
  // Tray setup
  // ==================================================================

  Future<void> _setupTray() async {
    final iconPath = _resolveTrayIconPath();

    try {
      await trayManager.setIcon(iconPath);
    } catch (e) {
      debugPrint('[DesktopManager] setIcon failed ($iconPath): $e');
      // جرّب أيقونة بديلة
      try {
        await trayManager.setIcon('assets/icons/tray_icon.png');
      } catch (_) {}
    }

    await trayManager.setToolTip('My VPN');
    await _rebuildMenu();
  }

  String _resolveTrayIconPath() {
    if (Platform.isWindows) {
      // Windows يفضّل .ico
      return 'assets/icons/tray_icon.ico';
    }
    // Linux/macOS يفضّلان .png (Template على macOS)
    if (Platform.isMacOS) {
      return 'assets/icons/tray_iconTemplate.png';
    }
    return 'assets/icons/tray_icon.png';
  }

  Future<void> _rebuildMenu() async {
    final menu = Menu(
      items: [
        MenuItem(
          key: 'show',
          label: 'فتح التطبيق',
        ),
        MenuItem.separator(),
        MenuItem(
          key: 'toggle_vpn',
          label: _vpnConnected ? 'قطع الاتصال' : 'اتصال',
        ),
        MenuItem.separator(),
        MenuItem(
          key: 'quit',
          label: 'خروج كامل',
        ),
      ],
    );
    await trayManager.setContextMenu(menu);
  }

  /// يُستدعى من main.dart/VpnController عند تغير حالة VPN
  /// لتحديث نص القائمة وأداة الشريط.
  Future<void> updateVpnState({required bool connected}) async {
    if (!_isDesktop || !_initialized) return;
    if (_vpnConnected == connected) return;
    _vpnConnected = connected;

    try {
      await _rebuildMenu();
      await trayManager.setToolTip(
        connected ? 'My VPN — متصل' : 'My VPN — غير متصل',
      );
    } catch (e) {
      debugPrint('[DesktopManager] updateVpnState failed: $e');
    }
  }

  // ==================================================================
  // Launch at startup
  // ==================================================================

  Future<void> _setupLaunchAtStartup() async {
    launchAtStartup.setup(
      appName: 'My VPN',
      appPath: Platform.resolvedExecutable,
      // packageName مطلوب على macOS فقط
      packageName: Platform.isMacOS ? 'com.example.myvpn' : null,
    );
  }

  /// تفعيل/تعطيل بدء التشغيل التلقائي.
  /// يُستدعى من واجهة الإعدادات.
  Future<bool> setLaunchAtStartup(bool enabled) async {
    if (!_isDesktop) return false;
    try {
      if (enabled) {
        await launchAtStartup.enable();
      } else {
        await launchAtStartup.disable();
      }
      debugPrint('[DesktopManager] launchAtStartup = $enabled');
      return true;
    } catch (e) {
      debugPrint('[DesktopManager] setLaunchAtStartup failed: $e');
      return false;
    }
  }

  Future<bool> isLaunchAtStartupEnabled() async {
    if (!_isDesktop) return false;
    try {
      return await launchAtStartup.isEnabled();
    } catch (e) {
      debugPrint('[DesktopManager] isLaunchAtStartupEnabled failed: $e');
      return false;
    }
  }

  // ==================================================================
  // Tray events
  // ==================================================================

  @override
  void onTrayIconMouseDown() {
    // نقرة يسرى → إظهار/إخفاء النافذة
    _toggleWindowVisibility();
  }

  @override
  void onTrayIconRightMouseDown() {
    // نقرة يمنى → إظهار القائمة
    trayManager.popUpContextMenu();
  }

  @override
  void onTrayMenuItemClick(MenuItem menuItem) {
    switch (menuItem.key) {
      case 'show':
        _showWindow();
        break;
      case 'toggle_vpn':
        onToggleVpnRequested?.call();
        break;
      case 'quit':
        _quit();
        break;
    }
  }

  // ==================================================================
  // Window events
  // ==================================================================

  @override
  void onWindowClose() {
    // ✅ اعتراض الإغلاق → إخفاء بدلاً من إنهاء
    if (_quitting) {
      // خروج حقيقي — اسمح بالإغلاق
      return;
    }
    debugPrint('[DesktopManager] window close → hiding to tray');
    _hideWindow();
  }

  @override
  void onWindowMinimize() {
    // التصغير العادي — لا نخفي لشريط النظام (يمكن للمستخدم فعله يدوياً)
    // إذا أردت الإخفاء التلقائي عند التصغير، ألغِ التعليق:
    // _hideWindow();
  }

  @override
  void onWindowFocus() {
    // لا شيء
  }

  @override
  void onWindowBlur() {
    // لا شيء
  }

  @override
  void onWindowMaximize() {}
  @override
  void onWindowUnmaximize() {}
  @override
  void onWindowRestore() {}
  @override
  void onWindowEnterFullScreen() {}
  @override
  void onWindowLeaveFullScreen() {}
  @override
  void onWindowMoved() {}
  @override
  void onWindowResize() {}
  @override
  void onWindowDestroy() {}

  // ==================================================================
  // Helpers — Window visibility
  // ==================================================================

  Future<void> _showWindow() async {
    try {
      if (!await windowManager.isVisible()) {
        await windowManager.show();
      }
      if (await windowManager.isMinimized()) {
        await windowManager.restore();
      }
      await windowManager.focus();
      onShowRequested?.call();
    } catch (e) {
      debugPrint('[DesktopManager] _showWindow failed: $e');
    }
  }

  Future<void> _hideWindow() async {
    try {
      await windowManager.hide();
    } catch (e) {
      debugPrint('[DesktopManager] _hideWindow failed: $e');
    }
  }

  Future<void> _toggleWindowVisibility() async {
    try {
      final visible = await windowManager.isVisible();
      if (visible) {
        await _hideWindow();
      } else {
        await _showWindow();
      }
    } catch (e) {
      debugPrint('[DesktopManager] _toggleWindowVisibility failed: $e');
    }
  }

  // ==================================================================
  // Quit
  // ==================================================================

  Future<void> _quit() async {
    if (_quitting) return;
    _quitting = true;
    debugPrint('[DesktopManager] quit requested — disconnecting VPN first');

    // 1. استدعِ onQuit (يقطع VPN)
    try {
      onQuitRequested?.call();
      // انتظر قليلاً لقطع الاتصال (لا تعلق طويلاً)
      await Future.delayed(const Duration(milliseconds: 800));
    } catch (e) {
      debugPrint('[DesktopManager] onQuit error: $e');
    }

    // 2. نظّف المستمعين
    try {
      windowManager.removeListener(this);
      trayManager.removeListener(this);
      await trayManager.destroy();
    } catch (e) {
      debugPrint('[DesktopManager] cleanup error: $e');
    }

    // 3. اسمح بالإغلاق ثم أغلق
    try {
      await windowManager.setPreventClose(false);
      await windowManager.close();
    } catch (e) {
      debugPrint('[DesktopManager] close error: $e');
    }

    // 4. خروج احتياطي — إذا لم يُغلق
    try {
      exit(0);
    } catch (_) {}
  }

  /// للاستخدام من واجهة الإعدادات — خروج كامل مبرمج.
  Future<void> quitApp() => _quit();

  // ==================================================================
  // dispose
  // ==================================================================

  Future<void> dispose() async {
    if (!_isDesktop) return;
    try {
      windowManager.removeListener(this);
      trayManager.removeListener(this);
    } catch (_) {}
    _initialized = false;
  }
}
