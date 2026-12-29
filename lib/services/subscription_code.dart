import 'dart:math';

import 'package:shared_preferences/shared_preferences.dart';

/// يولّد معرّف جهاز فريداً ويخزّنه محلياً بشكل دائم.
///
/// ⚠️ ملاحظة: هذا الملف كان اسمه `SubscriptionCode` سابقاً، لكن بعد فصل
/// `device_id` عن `code` (كود الاشتراك)، أصبح هذا الملف يُنشئ **معرّف الجهاز**
/// وليس كود الاشتراك. كود الاشتراك يُولّده الخادم عند الموافقة.
///
/// الصيغة: VPN-XXXX-XXXX-XXXX  (أحرف كبيرة + أرقام، بدون حروف ملتبسة)
/// — نفس الصيغة القديمة للحفاظ على التوافق مع الأجهزة المسجّلة سابقاً.
class SubscriptionCode {
  static const _key = 'subscription_code_v1';

  // أبجدية بدون 0/O/1/I/L لتقليل الالتباس عند الكتابة اليدوية
  static const _alphabet = '23456789ABCDEFGHJKMNPQRSTUVWXYZ';
  static const _groups = 3;
  static const _groupLen = 4;

  static String? _cached;

  /// يعيد معرّف الجهاز (يولّده إن لم يكن موجوداً).
  static Future<String> getOrCreate() async {
    if (_cached != null) return _cached!;

    final prefs = await SharedPreferences.getInstance();
    var code = prefs.getString(_key);

    if (code == null || code.isEmpty) {
      code = _generate();
      await prefs.setString(_key, code);
      await prefs.setString(
        'device_id_created_at',
        DateTime.now().toUtc().toIso8601String(),
      );
    }

    _cached = code;
    return code;
  }

  static String? get cached => _cached;

  /// توليد معرّف عشوائي آمن.
  static String _generate() {
    final rnd = Random.secure();
    final parts = <String>[];
    for (var g = 0; g < _groups; g++) {
      final buf = StringBuffer();
      for (var i = 0; i < _groupLen; i++) {
        buf.write(_alphabet[rnd.nextInt(_alphabet.length)]);
      }
      parts.add(buf.toString());
    }
    return 'VPN-${parts.join('-')}';
  }

  /// تحقق سريع من صيغة المعرّف.
  static bool isValidFormat(String code) {
    final re = RegExp(r'^VPN-[A-Z0-9]{4}-[A-Z0-9]{4}-[A-Z0-9]{4}$');
    return re.hasMatch(code.trim().toUpperCase());
  }

  /// تطبيع المعرّف (إزالة الفراغات + أحرف كبيرة).
  static String normalize(String code) =>
      code.trim().toUpperCase().replaceAll(RegExp(r'\s+'), '');
}
