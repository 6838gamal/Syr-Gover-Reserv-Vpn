import 'dart:convert';
import 'dart:io' show SocketException;
import 'dart:typed_data';

import 'package:crypto/crypto.dart';
import 'package:encrypt/encrypt.dart' as enc;
import 'package:http/http.dart' as http;

import '../models/subscription_state.dart';
import '../models/vpn_config.dart';
import 'subscription_code.dart';

/// خدمة الاشتراك: فحص الحالة، جلب الإعدادات المشفّرة، فك التشفير.
/// ⚠️ طلب الاشتراك يتم عبر واتساب — لا يوجد POST هنا.
class SubscriptionService {
  // ⚠️ عدّل حسب خادمك
  static const String baseUrl = 'https://your-server.example.com/api';
  static const String _sharedSecret = 'CHANGE_ME_STATIC_SHARED_SECRET_32B';

  final http.Client _client;

  SubscriptionService({http.Client? client}) : _client = client ?? http.Client();

  /// يفحص حالة الاشتراك بالكود.
  /// - عند انقطاع الشبكة → status = offline (وليس error)
  Future<SubscriptionState> checkStatus() async {
    try {
      final code = await SubscriptionCode.getOrCreate();
      final res = await _client
          .get(Uri.parse('$baseUrl/subscription/status?code=$code'))
          .timeout(const Duration(seconds: 15));

      if (res.statusCode == 200) {
        final body = jsonDecode(res.body) as Map<String, dynamic>;
        final s = body['status']?.toString() ?? 'unknown';
        return SubscriptionState(
          status: switch (s) {
            'approved' => SubscriptionStatus.approved,
            'rejected' => SubscriptionStatus.rejected,
            'pending' => SubscriptionStatus.pending,
            _ => SubscriptionStatus.unknown,
          },
          message: body['message']?.toString(),
          approvedAt: body['approvedAt'] != null
              ? DateTime.tryParse(body['approvedAt'].toString())
              : null,
          expiresAt: body['expiresAt'] != null
              ? DateTime.tryParse(body['expiresAt'].toString())
              : null,
        );
      }
      if (res.statusCode == 404) {
        // لم يُرسل طلب بعد
        return const SubscriptionState(
          status: SubscriptionStatus.unknown,
          message: 'لم يُرسل طلب اشتراك بعد',
        );
      }
      return SubscriptionState(
        status: SubscriptionStatus.error,
        message: 'فشل الفحص (${res.statusCode})',
      );
    } on SocketException {
      return const SubscriptionState(
        status: SubscriptionStatus.offline,
        message: 'لا يوجد اتصال بالإنترنت',
      );
    } on http.ClientException {
      return const SubscriptionState(
        status: SubscriptionStatus.offline,
        message: 'لا يوجد اتصال بالإنترنت',
      );
    } catch (e) {
      return const SubscriptionState(
        status: SubscriptionStatus.offline,
        message: 'تعذّر التحقق من الحالة',
      );
    }
  }

  /// يجلب الإعدادات المشفّرة ويفكّها ويعيد VpnConfig جاهزاً.
  Future<VpnConfig> fetchConfig() async {
    final code = await SubscriptionCode.getOrCreate();

    final res = await _client
        .get(Uri.parse('$baseUrl/config?code=$code'))
        .timeout(const Duration(seconds: 20));

    if (res.statusCode == 403) {
      throw Exception('الاشتراك غير مفعّل');
    }
    if (res.statusCode == 404) {
      throw Exception('لم يتم العثور على إعدادات لهذا الكود');
    }
    if (res.statusCode != 200) {
      throw Exception('فشل جلب الإعدادات (${res.statusCode})');
    }

    final body = jsonDecode(res.body) as Map<String, dynamic>;
    final encrypted = body['ciphertext'] as String;
    final ivB64 = body['iv'] as String;

    final confText = _decrypt(encrypted, ivB64, code);
    return VpnConfig.fromConf(confText, name: 'subscription');
  }

  // ── AES-256-GCM ─────────────────────────────────────────────
  enc.Key _deriveKey(String code) {
    final digest = sha256.convert(utf8.encode('$code|$_sharedSecret'));
    return enc.Key(Uint8List.fromList(digest.bytes));
  }

  String _decrypt(String ciphertextB64, String ivB64, String code) {
    final key = _deriveKey(code);
    final iv = enc.IV.fromBase64(ivB64);
    final encrypter = enc.Encrypter(enc.AES(key, mode: enc.AESMode.gcm));
    return encrypter.decrypt(
      enc.Encrypted.fromBase64(ciphertextB64),
      iv: iv,
    );
  }

  void dispose() => _client.close();
}
