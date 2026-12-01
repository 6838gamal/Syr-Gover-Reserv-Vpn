import 'dart:io' show File, FileMode, Platform;
import 'package:flutter/foundation.dart' show debugPrint, kIsWeb;

/// Logger يكتب إلى stdout + ملف على القرص.
/// يعمل في Release وDebug.
class StartupLogger {
  static File? _file;
  static bool _initialized = false;

  /// مسار الملف:
  /// - Windows: %LOCALAPPDATA%\<app>\startup.log
  /// - Android/Linux/macOS: مجلد مؤقت
  static Future<void> initialize() async {
    if (_initialized) return;
    _initialized = true;
    if (kIsWeb) return;

    try {
      String path;
      if (Platform.isWindows) {
        final localAppData = Platform.environment['LOCALAPPDATA'];
        final dir = Directory('$localAppData\\VpnApp');
        if (!await dir.exists()) await dir.create(recursive: true);
        path = '${dir.path}\\startup.log';
      } else {
        path = '${Directory.systemTemp.path}/vpn_startup.log';
      }

      _file = File(path);
      // ابدأ الملف من جديد في كل تشغيل
      await _file!.writeAsString(
        '=== Startup ${DateTime.now().toIso8601String()} ===\n',
        mode: FileMode.write,
        flush: true,
      );
      debugPrint('[StartupLogger] log file: $path');
    } catch (e) {
      debugPrint('[StartupLogger] init failed: $e');
      _file = null;
    }
  }

  static void log(String msg) {
    debugPrint(msg);
    final f = _file;
    if (f == null) return;
    try {
      f.writeAsStringSync(
        '${DateTime.now().toIso8601String()} $msg\n',
        mode: FileMode.append,
        flush: true,
      );
    } catch (_) {}
  }
}
