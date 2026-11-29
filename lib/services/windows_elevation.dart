import 'dart:io' show Platform, Process, exit;

import 'package:flutter/foundation.dart' show debugPrint;

/// رفع الصلاحيات على Windows — نسخة مُحصَّنة.
///
/// استراتيجية متعددة المستويات:
/// 1. فحص الصلاحيات عبر Integrity Level (S-1-16-*) فقط.
/// 2. رفع الصلاحيات عبر PowerShell مع تمرير `--elevated`.
/// 3. فحص بديل عبر cmd + PowerShell مع PID + انتظار ذكي.
/// 4. انتظار ذكي لبدء العملية الجديدة (بدون تعليق).
class WindowsElevation {
  /// الوسيط الذي يُمرَّر للعملية المرفوعة حتى يتخطى C++ فحص الـ Mutex.
  static const String _elevatedFlag = '--elevated';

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
  /// ثم يخرج من العملية الحالية.
  ///
  /// يعيد `false` إذا فشل الطلب (المستخدم رفض UAC أو فشل كل الأساليب).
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

    return false;
  }

  // ══════════════════════════════════════════════════════════════════
  // المحاولة 1 — PowerShell مباشرة
  // ══════════════════════════════════════════════════════════════════

  static Future<bool> _tryPowerShell(String exePath) async {
    try {
      // escape علامات الاقتباس المفردة لـ PowerShell
      final escaped = exePath.replaceAll("'", "''");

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
              "-Verb RunAs -PassThru | Select-Object -ExpandProperty Id",
        ],
        runInShell: false,
      ).timeout(const Duration(seconds: 30));

      if (r.exitCode != 0) return false;

      final pidStr = (r.stdout as String).trim();
      final pid = int.tryParse(pidStr);
      if (pid == null || pid <= 0) return false;

      await _waitForNewProcessStart(pid);
      exit(0);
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

      // نطلب من PowerShell إرجاع PID العملية الجديدة
      final cmd =
          'powershell -NoProfile -ExecutionPolicy Bypass -Command '
          '"Start-Process -FilePath \\"$escaped\\" '
          '-ArgumentList $_elevatedFlag '
          '-Verb RunAs -PassThru | Select-Object -ExpandProperty Id"';

      final r = await Process.run(
        'cmd.exe',
        ['/c', cmd],
        runInShell: false,
      ).timeout(const Duration(seconds: 30));

      if (r.exitCode != 0) return false;

      final pidStr = (r.stdout as String).trim();
      final pid = int.tryParse(pidStr);
      if (pid == null || pid <= 0) return false;

      await _waitForNewProcessStart(pid);
      exit(0);
    } catch (e) {
      debugPrint('[elevation] _tryCmdPowerShell failed: $e');
      return false;
    }
  }

  // ══════════════════════════════════════════════════════════════════
  // انتظار ذكي — يتحقق من العمود الثاني (PID) بدقة
  // ══════════════════════════════════════════════════════════════════

  static Future<void> _waitForNewProcessStart(int pid) async {
    const maxWait = Duration(seconds: 2);
    const checkInterval = Duration(milliseconds: 200);
    final deadline = DateTime.now().add(maxWait);

    while (DateTime.now().isBefore(deadline)) {
      try {
        final r = await Process.run(
          'tasklist',
          ['/FI', 'PID eq $pid', '/NH'],
          runInShell: false,
        ).timeout(const Duration(seconds: 2));

        if (r.exitCode == 0) {
          final out = (r.stdout as String).trim();
          if (out.isNotEmpty && !out.toLowerCase().contains('no tasks')) {
            // tasklist /NH يعيد: image_name  PID  session  ...
            // نتحقق أن العمود الثاني == pid (وليس مجرد contains)
            final fields = out.split(RegExp(r'\s+'));
            if (fields.length >= 2 && fields[1] == '$pid') {
              await Future.delayed(const Duration(milliseconds: 300));
              return;
            }
          }
        }
      } catch (_) {}

      await Future.delayed(checkInterval);
    }

    // إذا انتهت المهلة، اخرج على أي حال (PID كان صالحاً)
    await Future.delayed(const Duration(milliseconds: 500));
  }
}
