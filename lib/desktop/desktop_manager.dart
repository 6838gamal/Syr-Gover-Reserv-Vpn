import 'dart:io';

import 'package:flutter/foundation.dart';
import 'package:flutter/material.dart';
import 'package:launch_at_startup/launch_at_startup.dart';
import 'package:tray_manager/tray_manager.dart';
import 'package:window_manager/window_manager.dart';

/// نوع callback غير متزامن يُنتظر فعلياً.
typedef AsyncVoidCallback = Future<void> Function();

/// مدير سطح المكتب: System Tray + Hide on Close + Launch at Startup.
class DesktopManager with TrayListener, WindowListener {
  static final DesktopManager _instance = DesktopManager._internal();
  factory DesktopManager() => _instance;
  DesktopManager._internal();

  bool _initialized = false;
  bool _quitting = false;

  // ── Callbacks من main.dart ──────────────────────────────────
  AsyncVoidCallback? onQuitRequested;
  VoidCallback? onShowRequested;
  VoidCallback? onToggleVpnRequested;

  bool _vpnConnected = false;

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

    // 1. تهيئة window_manager
    await windowManager.ensureInitialized();

    // ✅ العنوان يطابق FindWindowW في C++
    // ✅ الحجم يطابق Size(400, 700) في main.cpp لتجنّب وميض التحجيم
    const windowOptions = WindowOptions(
      size: Size(400, 700),
      minimumSize: Size(400, 700),
      center: true,
      title: 'DefyxVPN',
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
    }

    // 5. بدء التشغيل التلقائي (لا يُفعَّل تلقائياً)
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
      try {
        await trayManager.setIcon('assets/icons/tray_icon.png');
      } catch (_) {}
    }

    await trayManager.setToolTip('DefyxVPN');
    await _rebuildMenu();
  }

  String _resolveTrayIconPath() {
    if (Platform.isWindows) {
      return 'assets/icons/tray_icon.ico';
    }
    if (Platform.isMacOS) {
      return 'assets/icons/tray_iconTemplate.png';
    }
    return 'assets/icons/tray_icon.png';
  }

  Future<void> _rebuildMenu() async {
    final menu = Menu(
      items: [
        MenuItem(key: 'show', label: 'فتح التطبيق'),
        MenuItem.separator(),
        MenuItem(
          key: 'toggle_vpn',
          label: _vpnConnected ? 'قطع الاتصال' : 'اتصال',
        ),
        MenuItem.separator(),
        MenuItem(key: 'quit', label: 'خروج كامل'),
      ],
    );
    await trayManager.setContextMenu(menu);
  }

  Future<void> updateVpnState({required bool connected}) async {
    if (!_isDesktop || !_initialized) return;
    if (_vpnConnected == connected) return;
    _vpnConnected = connected;

    try {
      await _rebuildMenu();
      await trayManager.setToolTip(
        connected ? 'DefyxVPN — متصل' : 'DefyxVPN — غير متصل',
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
      appName: 'DefyxVPN',
      appPath: Platform.resolvedExecutable,
      packageName: Platform.isMacOS ? 'com.example.defyxvpn' : null,
    );
  }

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
    _toggleWindowVisibility();
  }

  @override
  void onTrayIconRightMouseDown() {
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
    if (_quitting) return;
    debugPrint('[DesktopManager] window close → hiding to tray');
    _hideWindow();
  }

  @override
  void onWindowMinimize() {}

  @override
  void onWindowFocus() {}

  @override
  void onWindowBlur() {}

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
  // Helpers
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
  // Quit — ينتظر onQuitRequested فعلياً
  // ==================================================================

  Future<void> _quit() async {
    if (_quitting) return;
    _quitting = true;
    debugPrint('[DesktopManager] quit requested — disconnecting VPN first');

    // 1. انتظر onQuitRequested (يقطع VPN + ينظّف المستمعين)
    try {
      await onQuitRequested?.call();
    } catch (e) {
      debugPrint('[DesktopManager] onQuit error: $e');
    }

    // 2. حدّث الأداة قبل إغلاق الشريط
    try {
      await updateVpnState(connected: false);
    } catch (_) {}

    // 3. نظّف المستمعين + الشريط
    try {
      windowManager.removeListener(this);
      trayManager.removeListener(this);
      await trayManager.destroy();
    } catch (e) {
      debugPrint('[DesktopManager] cleanup error: $e');
    }

    // 4. اسمح بالإغلاق ثم أغلق — C++ سيتولى إنهاء حلقة الرسائل
    try {
      await windowManager.setPreventClose(false);
      await windowManager.close();
    } catch (e) {
      debugPrint('[DesktopManager] close error: $e');
    }

    // 5. خروج احتياطي إذا لم يُغلق خلال 2 ثانية
    Future.delayed(const Duration(seconds: 2), () {
      debugPrint('[DesktopManager] fallback exit(0)');
      exit(0);
    });
  }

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
