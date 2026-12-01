import 'dart:io' show File, FileMode, Directory, Platform, pid;
import 'package:flutter/foundation.dart' show debugPrint, kIsWeb;

/// Logger يكتب إلى stdout + ملف على القرص.
/// يعمل في Release وDebug.
///
/// مسار الملف:
/// - Windows: `%LOCALAPPDATA%\VpnApp\startup.log`
/// - Android/Linux/macOS: `${Directory.systemTemp.path}/vpn_startup.log`
///
/// كل تشغيل يبدأ ملفاً جديداً (mode: write).
/// السجلات تُكتب بـ flush فوري حتى لو مات التطبيق.
class StartupLogger {
  static File? _file;
  static bool _initialized = false;

  /// المسار الفعلي للملف (للعرض في الواجهة إن لزم).
  static String? get logPath => _file?.path;

  /// يُستدعى مرة واحدة في بداية main() بعد ensureInitialized.
  static Future<void> initialize() async {
    if (_initialized) return;
    _initialized = true;
    if (kIsWeb) return;

    try {
      String path;
      if (Platform.isWindows) {
        final localAppData = Platform.environment['LOCALAPPDATA'];
        if (localAppData == null || localAppData.isEmpty) {
          // احتياطي إذا لم يكن LOCALAPPDATA متاحاً
          path = '${Directory.systemTemp.path}\\vpn_startup.log';
        } else {
          final dir = Directory('$localAppData\\VpnApp');
          if (!await dir.exists()) {
            await dir.create(recursive: true);
          }
          path = '${dir.path}\\startup.log';
        }
      } else {
        path = '${Directory.systemTemp.path}/vpn_startup.log';
      }

      _file = File(path);
      // ابدأ الملف من جديد في كل تشغيل
      await _file!.writeAsString(
        '=== Startup ${DateTime.now().toIso8601String()} ===\n'
        'executable=${Platform.resolvedExecutable}\n'
        'pid=$pid\n'
        '============================================\n',
        mode: FileMode.write,
        flush: true,
      );
      debugPrint('[StartupLogger] log file: $path');
    } catch (e) {
      debugPrint('[StartupLogger] init failed: $e');
      _file = null;
    }
  }

  /// سجل سطراً. يكتب إلى stdout + الملف (إن وُجد).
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
