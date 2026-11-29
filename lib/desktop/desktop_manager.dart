import 'dart:io';
import 'package:flutter/foundation.dart';
import 'package:flutter/material.dart';
import 'package:tray_manager/tray_manager.dart';
import 'package:window_manager/window_manager.dart';
import 'package:launch_at_startup/launch_at_startup.dart';

class DesktopManager with TrayListener, WindowListener {
  static final DesktopManager _instance = DesktopManager._();
  factory DesktopManager() => _instance;
  DesktopManager._();

  bool _initialized = false;
  VoidCallback? onQuitRequested;
  VoidCallback? onShowRequested;
  VoidCallback? onToggleVpnRequested;

  /// يُستدعى مرة واحدة في main() قبل runApp
  Future<void> initialize({
    required VoidCallback onQuit,
    required VoidCallback onShow,
    required VoidCallback onToggleVpn,
  }) async {
    if (!_isDesktop) return;
    if (_initialized) return;

    onQuitRequested = onQuit;
    onShowRequested = onShow;
    onToggleVpnRequested = onToggleVpn;

    await windowManager.ensureInitialized();

    // ✅ إعدادات النافذة
    const windowOptions = WindowOptions(
      size: Size(900, 650),
      minimumSize: Size(600, 450),
      center: true,
      title: 'My VPN',
      skipTaskbar: false,
    );

    await windowManager.waitUntilReadyToShow(windowOptions, () async {
      await windowManager.show();
      await windowManager.focus();
    });

    windowManager.addListener(this);
    trayManager.addListener(this);

    // ✅ اعتراض زر الإغلاق → إخفاء بدلاً من إنهاء
    await windowManager.setPreventClose(true);

    // ✅ أيقونة شريط النظام
    await _setupTray();

    // ✅ بدء تلقائي عند تسجيل الدخول
    await _setupLaunchAtStartup();

    _initialized = true;
    debugPrint('[DesktopManager] initialized');
  }

  Future<void> _setupTray() async {
    final iconPath = Platform.isWindows
        ? 'assets/icons/tray_icon.ico'
        : 'assets/icons/tray_icon.png';

    await trayManager.setIcon(iconPath);
    await trayManager.setToolTip('My VPN');

    final menu = Menu(items: [
      MenuItem(key: 'show', label: 'فتح التطبيق'),
      MenuItem.separator(),
      MenuItem(key: 'toggle_vpn', label: 'اتصال / قطع'),
      MenuItem.separator(),
      MenuItem(key: 'quit', label: 'خروج كامل'),
    ]);
    await trayManager.setContextMenu(menu);
  }

  Future<void> _setupLaunchAtStartup() async {
    launchAtStartup.setup(
      appName: 'My VPN',
      appPath: Platform.resolvedExecutable,
      packageName: 'com.example.myvpn',
    );
    // لا تفرض التشغيل التلقائي — فعّله من الإعدادات
  }

  // ------------------------------------------------------------------
  // Tray events
  // ------------------------------------------------------------------

  @override
  void onTrayIconMouseDown() {
    _showWindow();
  }

  @override
  void onTrayIconRightMouseDown() async {
    await trayManager.popUpContextMenu();
  }

  @override
  void onTrayMenuItemClick(MenuItem menuItem) async {
    switch (menuItem.key) {
      case 'show':
        _showWindow();
        break;
      case 'toggle_vpn':
        onToggleVpnRequested?.call();
        break;
      case 'quit':
        await _quit();
        break;
    }
  }

  // ------------------------------------------------------------------
  // Window events
  // ------------------------------------------------------------------

  @override
  void onWindowClose() async {
    // ✅ بدلاً من الإغلاق → أخفِ النافذة
    debugPrint('[DesktopManager] window close requested → hiding');
    await windowManager.hide();
    await _updateTrayTooltip();
  }

  @override
  void onWindowMinimize() async {
    // ✅ تصغير → أخفِ لشريط النظام (اختياري)
    // إذا أردت التصغير العادي، احذف هذا السطر
    // await windowManager.hide();
  }

  // ------------------------------------------------------------------
  // Helpers
  // ------------------------------------------------------------------

  Future<void> _showWindow() async {
    if (!await windowManager.isVisible()) {
      await windowManager.show();
    }
    await windowManager.focus();
    onShowRequested?.call();
  }

  Future<void> _updateTrayTooltip() async {
    await trayManager.setToolTip('My VPN — يعمل في الخلفية');
  }

  Future<void> _quit() async {
    debugPrint('[DesktopManager] quit requested');
    onQuitRequested?.call();
    await trayManager.destroy();
    windowManager.removeListener(this);
    trayManager.removeListener(this);
    await windowManager.setPreventClose(false);
    await windowManager.close();
    exit(0);
  }

  Future<void> setLaunchAtStartup(bool enabled) async {
    if (!_isDesktop) return;
    if (enabled) {
      await launchAtStartup.enable();
    } else {
      await launchAtStartup.disable();
    }
  }

  bool get _isDesktop =>
      !kIsWeb && (Platform.isWindows || Platform.isLinux || Platform.isMacOS);
}
