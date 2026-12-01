import 'dart:io' show Platform, Process, exit;

import 'package:flutter/foundation.dart' show debugPrint;

/// رفع الصلاحيات على Windows — نسخة مُحصَّنة.
///
/// استراتيجية متعددة المستويات:
/// 1. فحص الصلاحيات عبر Integrity Level (S-1-16-*) فقط.
/// 2. رفع الصلاحيات عبر PowerShell مع تمرير `--elevated`.
/// 3. فحص بديل عبر cmd + PowerShell مع PID + انتظار ذكي.
/// 4. انتظار ذكي لبدء العملية الجديدة (بدون تعليق).
/// 5. لا نخرج من العملية الأصلية إلا بعد التأكد من أن العملية الجديدة حيّة.
class WindowsElevation {
  /// الوسيط الذي يُمرَّر للعملية المرفوعة حتى يتخطى C++ فحص الـ Mutex
  /// ويتخطى main() فحص isAdmin مجدداً.
  static const String _elevatedFlag = '--elevated';

  /// يُنهي العملية ولا يعود — Dart يفهم Never فيمنع dead_code.
  static Never _exitNow() => exit(0);

  // ══════════════════════════════════════════════════════════════════
  // isAdmin — فحص Integrity Level
  // ══════════════════════════════════════════════════════════════════

  /// هل نعمل كمسؤول على Windows؟
  /// على غير Windows → true دائماً.
  ///
  /// ملاحظة مهمة: لا نفحص S-1-5-32-544 (Administrators group) لأنه يظهر
  /// حتى في وضع UAC غير المرفوع (deny-only)، مما يعطي إيجابية كاذبة.
  /// نعتمد فقط على Integrity Level:
  ///   - S-1-16-12288 = High Integrity (مسؤول)
  ///   - S-1-16-16384 = System Integrity
  static Future<bool> isAdmin() async {
    if (!Platform.isWindows) return true;

    // المحاولة 1: net session (سريعة)
    try {
      final r = await Process.run('net', ['session'], runInShell: false)
          .timeout(const Duration(seconds: 3));
      if (r.exitCode == 0) return true;
    } catch (_) {}

    // المحاولة 2: whoami /groups — فحص Integrity Level فقط
    try {
      final r = await Process.run('whoami', ['/groups'], runInShell: false)
          .timeout(const Duration(seconds: 3));
      if (r.exitCode == 0) {
        final out = (r.stdout as String).toUpperCase();
        if (out.contains('S-1-16-12288') || out.contains('S-1-16-16384')) {
          return true;
        }
      }
    } catch (_) {}

    // المحاولة 3: fsutil (يتطلب مسؤول)
    try {
      final r = await Process.run(
        'fsutil',
        ['dirty', 'query', 'C:'],
        runInShell: false,
      ).timeout(const Duration(seconds: 3));
      if (r.exitCode == 0) return true;
    } catch (_) {}

    return false;
  }

  // ══════════════════════════════════════════════════════════════════
  // requestElevationAndExit
  // ══════════════════════════════════════════════════════════════════

  /// يطلب رفع الصلاحيات ويعيد تشغيل التطبيق مع `--elevated`،
  /// ثم يخرج من العملية الحالية **فقط إذا تأكد أن العملية الجديدة بدأت**.
  ///
  /// يعيد `false` إذا فشل الطلب (المستخدم رفض UAC أو فشل كل الأساليب).
  /// في هذه الحالة **لا نخرج** — يُترك للمتصل عرض شاشة الخطأ.
  static Future<bool> requestElevationAndExit() async {
    if (!Platform.isWindows) return true;

    final exePath = Platform.resolvedExecutable;
    if (exePath.isEmpty) return false;

    // لا ترفع في وضع التطوير — resolvedExecutable قد يكون flutter_tester.exe
    final lower = exePath.toLowerCase();
    if (!lower.endsWith('.exe') || lower.contains('flutter_tester')) {
      debugPrint('[elevation] dev mode detected — skipping elevation');
      return true;
    }

    // المحاولة 1: PowerShell مباشرة
    if (await _tryPowerShell(exePath)) return true;

    // المحاولة 2: cmd + PowerShell (احتياطي)
    if (await _tryCmdPowerShell(exePath)) return true;

    debugPrint('[elevation] all elevation attempts failed');
    return false;
  }

  // ══════════════════════════════════════════════════════════════════
  // المحاولة 1 — PowerShell مباشرة
  // ══════════════════════════════════════════════════════════════════

  static Future<bool> _tryPowerShell(String exePath) async {
    try {
      // escape علامات الاقتباس المفردة لـ PowerShell
      final escaped = exePath.replaceAll("'", "''");
      final workDir = _parentDir(escaped);

      final r = await Process.run(
        'powershell.exe',
        [
          '-NoProfile',
          '-NonInteractive',
          '-ExecutionPolicy',
          'Bypass',
          '-Command',
          "Start-Process -FilePath '$escaped' "
              "-ArgumentList '$_elevatedFlag' "
              "-WorkingDirectory '$workDir' "
              "-Verb RunAs -PassThru | Select-Object -ExpandProperty Id",
        ],
        runInShell: false,
      ).timeout(const Duration(seconds: 30));

      if (r.exitCode != 0) {
        debugPrint('[elevation] PS exitCode=${r.exitCode} '
            'stderr=${r.stderr}');
        return false;
      }

      final pidStr = (r.stdout as String).trim();
      debugPrint('[elevation] PS launched pid=$pidStr');
      final childPid = int.tryParse(pidStr);
      if (childPid == null || childPid <= 0) return false;

      final alive = await _waitForNewProcessStart(childPid);
      if (alive) {
        // ✅ تأكدنا أن العملية الجديدة حيّة → اخرج
        _exitNow();
      }

      // لم نتأكد — لكن قد تكون بدأت. لا نخرج، نجرّب الاحتياطي.
      debugPrint('[elevation] PS pid=$childPid not confirmed alive — fallback');
      return false;
    } catch (e) {
      debugPrint('[elevation] _tryPowerShell failed: $e');
      return false;
    }
  }

  // ══════════════════════════════════════════════════════════════════
  // المحاولة 2 — cmd + PowerShell (احتياطي) — مع PID
  // ══════════════════════════════════════════════════════════════════

  static Future<bool> _tryCmdPowerShell(String exePath) async {
    try {
      final escaped = exePath.replaceAll('"', '""');
      final workDir = _parentDir(escaped);

      // نطلب من PowerShell إرجاع PID العملية الجديدة
      final cmd =
          'powershell -NoProfile -ExecutionPolicy Bypass -Command '
          '"Start-Process -FilePath \\"$escaped\\" '
          '-ArgumentList $_elevatedFlag '
          '-WorkingDirectory \\"$workDir\\" '
          '-Verb RunAs -PassThru | Select-Object -ExpandProperty Id"';

      final r = await Process.run(
        'cmd.exe',
        ['/c', cmd],
        runInShell: false,
      ).timeout(const Duration(seconds: 30));

      if (r.exitCode != 0) {
        debugPrint('[elevation] cmd exitCode=${r.exitCode} '
            'stderr=${r.stderr}');
        return false;
      }

      final pidStr = (r.stdout as String).trim();
      debugPrint('[elevation] cmd launched pid=$pidStr');
      final childPid = int.tryParse(pidStr);
      if (childPid == null || childPid <= 0) return false;

      final alive = await _waitForNewProcessStart(childPid);
      if (alive) {
        _exitNow();
      }

      debugPrint('[elevation] cmd pid=$childPid not confirmed alive');
      return false;
    } catch (e) {
      debugPrint('[elevation] _tryCmdPowerShell failed: $e');
      return false;
    }
  }

  // ══════════════════════════════════════════════════════════════════
  // انتظار ذكي — يتحقق من العمود الثاني (PID) بدقة
  // ══════════════════════════════════════════════════════════════════

  /// يعيد `true` إذا تأكدنا أن PID حيّ، `false` إذا انتهت المهلة.
  /// **لا يخرج من العملية.**
  static Future<bool> _waitForNewProcessStart(int targetPid) async {
    const maxWait = Duration(seconds: 3);
    const checkInterval = Duration(milliseconds: 150);
    final deadline = DateTime.now().add(maxWait);

    while (DateTime.now().isBefore(deadline)) {
      try {
        final r = await Process.run(
          'tasklist',
          ['/FI', 'PID eq $targetPid', '/NH'],
          runInShell: false,
        ).timeout(const Duration(seconds: 2));

        if (r.exitCode == 0) {
          final out = (r.stdout as String).trim();
          if (out.isNotEmpty && !out.toLowerCase().contains('no tasks')) {
            // tasklist /NH يعيد: image_name  PID  session  ...
            // نتحقق أن العمود الثاني == targetPid (وليس مجرد contains)
            final fields = out.split(RegExp(r'\s+'));
            if (fields.length >= 2 && fields[1] == '$targetPid') {
              // مهلة صغيرة إضافية للتأكد من أن العملية لم تمت فوراً
              await Future.delayed(const Duration(milliseconds: 300));
              // تحقق ثانٍ
              try {
                final r2 = await Process.run(
                  'tasklist',
                  ['/FI', 'PID eq $targetPid', '/NH'],
                  runInShell: false,
                ).timeout(const Duration(seconds: 2));
                if (r2.exitCode == 0) {
                  final out2 = (r2.stdout as String).trim();
                  if (out2.isNotEmpty &&
                      !out2.toLowerCase().contains('no tasks')) {
                    return true;
                  }
                }
              } catch (_) {}
            }
          }
        }
      } catch (_) {}

      await Future.delayed(checkInterval);
    }

    return false;
  }

  // ══════════════════════════════════════════════════════════════════
  // مساعد: مجلد الأب لمسار
  // ══════════════════════════════════════════════════════════════════

  static String _parentDir(String path) {
    final idx = path.lastIndexOf('\\');
    if (idx <= 0) return path;
    return path.substring(0, idx);
  }
}
