import 'package:url_launcher/url_launcher.dart';

/// يفتح محادثة واتساب مع رقم الإدارة مع نص جاهز.
class WhatsAppLauncher {
  // رقم الإدارة (بصيغة دولية بدون + أو مسافات)
  static const String adminPhone = '6285659456916';

  /// نص الطلب الجاهز.
  static String buildMessage({required String code}) {
    return 'مرحباً إدارة SY VPN 👋\n\n'
        'أرغب في طلب اشتراك.\n'
        'كود الاشتراك الخاص بي:\n'
        '$code\n\n'
        'يرجى تفعيل الاشتراك. شكراً.';
  }

  /// يفتح واتساب مع النص. يعيد false إن فشل.
  static Future<bool> openWithCode(String code) async {
    final text = Uri.encodeComponent(buildMessage(code: code));
    final uri = Uri.parse('https://wa.me/$adminPhone?text=$text');
    try {
      return await launchUrl(uri, mode: LaunchMode.externalApplication);
    } catch (_) {
      return false;
    }
  }
}
