import 'dart:io' show Platform, Process, exit;

/// رفع الصلاحيات على Windows — نسخة مُحصَّنة لأعلى احتمالات النجاح.
///
/// استراتيجية متعددة المستويات:
/// 1. فحص الصلاحيات بطريقتين (net session ثم whoami /groups).
/// 2. رفع الصلاحيات عبر PowerShell مع escape كامل للمسار.
/// 3. فحص بديل عبر `runas` إذا فشل PowerShell.
/// 4. انتظار ذكي لبدء العملية الجديدة (بدون تعليق).
class WindowsElevation {
  // ══════════════════════════════════════════════════════════════════
  // isAdmin — فحص متعدد المستويات
  // ══════════════════════════════════════════════════════════════════

  /// هل نعمل كمسؤول على Windows؟
  /// على غير Windows → true دائماً.
  static Future<bool> isAdmin() async {
    if (!Platform.isWindows) return true;

    // المحاولة 1: net session (سريعة، لكن قد تفشل إذا كانت خدمة
    // LanmanServer متوقفة)
    try {
      final r = await Process.run('net', ['session'])
          .timeout(const Duration(seconds: 3));
      if (r.exitCode == 0) return true;
    } catch (_) {
      // تجاهل — جرّب المحاولة 2
    }

    // المحاولة 2: whoami /groups — يتحقق من SID الإداري
    try {
      final r = await Process.run('whoami', ['/groups'])
          .timeout(const Duration(seconds: 3));
      if (r.exitCode == 0) {
        final out = (r.stdout as String).toUpperCase();
        // S-1-16-12288 = High Integrity Level (مسؤول)
        // S-1-16-16384 = System Integrity Level (نظام)
        // S-1-5-32-544 = Administrators group
        if (out.contains('S-1-16-12288') ||
            out.contains('S-1-16-16384') ||
            out.contains('S-1-5-32-544')) {
          return true;
        }
      }
    } catch (_) {
      // تجاهل — جرّب المحاولة 3
    }

    // المحاولة 3: fsutil (متاح على كل Windows، يتطلب مسؤول)
    try {
      final r = await Process.run('fsutil', ['dirty', 'query', 'C:'])
          .timeout(const Duration(seconds: 3));
      if (r.exitCode == 0) return true;
    } catch (_) {}

    return false;
  }

  // ══════════════════════════════════════════════════════════════════
  // requestElevationAndExit — رفع الصلاحيات
  // ══════════════════════════════════════════════════════════════════

  /// يطلب رفع الصلاحيات ويعيد تشغيل التطبيق، ثم يخرج من العملية الحالية.
  ///
  /// يعيد `false` إذا فشل الطلب (المستخدم رفض UAC أو فشل كل الأساليب).
  static Future<bool> requestElevationAndExit() async {
    if (!Platform.isWindows) return true;

    final exePath = Platform.resolvedExecutable;
    if (exePath.isEmpty) return false;

    // المحاولة 1: PowerShell مع Start-Process -Verb RunAs
    if (await _tryPowerShell(exePath)) return true;

    // المحاولة 2: cmd مع PowerShell (بديل إذا فشل powershell مباشرة)
    if (await _tryCmdPowerShell(exePath)) return true;

    // فشل كل شيء
    return false;
  }

  // ══════════════════════════════════════════════════════════════════
  // المحاولة 1 — PowerShell مباشرة
  // ══════════════════════════════════════════════════════════════════

  static Future<bool> _tryPowerShell(String exePath) async {
    try {
      // ✅ escape علامات الاقتباس المفردة لـ PowerShell
      final escaped = exePath.replaceAll("'", "''");

      final r = await Process.run(
        'powershell.exe',
        [
          '-NoProfile',
          '-NonInteractive',
          '-ExecutionPolicy',
          'Bypass',
          '-Command',
          "Start-Process -FilePath '$escaped' -Verb RunAs -PassThru | "
              "Select-Object -ExpandProperty Id",
        ],
        runInShell: false,
      ).timeout(const Duration(seconds: 30));

      if (r.exitCode != 0) return false;

      // ✅ تأكد أن العملية الجديدة بدأت (PID > 0)
      final pidStr = (r.stdout as String).trim();
      final pid = int.tryParse(pidStr);
      if (pid == null || pid <= 0) return false;

      // ✅ انتظار ذكي: العملية بدأت، انتظر قليلاً ثم اخرج
      await _waitForNewProcessStart(pid);
      exit(0);
    } catch (_) {
      return false;
    }
  }

  // ══════════════════════════════════════════════════════════════════
  // المحاولة 2 — cmd + PowerShell (احتياطي)
  // ══════════════════════════════════════════════════════════════════

  static Future<bool> _tryCmdPowerShell(String exePath) async {
    try {
      final escaped = exePath.replaceAll('"', '""');
      final cmd =
          'powershell -NoProfile -Command "Start-Process -FilePath \\"$escaped\\" -Verb RunAs"';

      final r = await Process.run(
        'cmd.exe',
        ['/c', cmd],
        runInShell: false,
      ).timeout(const Duration(seconds: 30));

      if (r.exitCode != 0) return false;

      await Future.delayed(const Duration(milliseconds: 1000));
      exit(0);
    } catch (_) {
      return false;
    }
  }

  // ══════════════════════════════════════════════════════════════════
  // انتظار ذكي — لا يعلق، لكنه يتأكد أن العملية الجديدة حية
  // ══════════════════════════════════════════════════════════════════

  static Future<void> _waitForNewProcessStart(int pid) async {
    // ننتظر حتى 2 ثانية، نتحقق كل 200ms
    const maxWait = Duration(seconds: 2);
    const checkInterval = Duration(milliseconds: 200);
    final deadline = DateTime.now().add(maxWait);

    while (DateTime.now().isBefore(deadline)) {
      try {
        // tasklist /FI "PID eq <pid>" /NH — يتحقق إن كانت العملية حية
        final r = await Process.run(
          'tasklist',
          ['/FI', 'PID eq $pid', '/NH'],
        ).timeout(const Duration(seconds: 2));

        if (r.exitCode == 0) {
          final out = (r.stdout as String).trim();
          if (out.isNotEmpty &&
              !out.toLowerCase().contains('no tasks') &&
              out.contains('$pid')) {
            // العملية حية — انتظر 300ms إضافية لضمان الجاهزية
            await Future.delayed(const Duration(milliseconds: 300));
            return;
          }
        }
      } catch (_) {
        // تجاهل — استمر في الانتظار
      }
      await Future.delayed(checkInterval);
    }

    // إذا انتهت المهلة، اخرج على أي حال (لأن PID كان صالحاً)
    await Future.delayed(const Duration(milliseconds: 500));
  }
}
