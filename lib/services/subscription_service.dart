import 'dart:convert';
import 'dart:io' show SocketException;
import 'dart:typed_data';

import 'package:crypto/crypto.dart';
import 'package:encrypt/encrypt.dart' as enc;
import 'package:http/http.dart' as http;

import '../models/subscription_state.dart';
import '../models/vpn_config.dart';
import 'env.dart';
import 'subscription_cache.dart';
import 'subscription_code.dart';

/// خدمة الاشتراك: فحص الحالة، تسجيل الجهاز، جلب الإعدادات المشفّرة، فك التشفير.
/// ⚠️ لا تحقق تلقائي — كل الاستدعاءات يدوية.
class SubscriptionService {
  final http.Client _client;

  SubscriptionService({http.Client? client}) : _client = client ?? http.Client();

  /// الهيدرز المشتركة لكل طلب.
  Map<String, String> _headers() => {
        if (Env.apiKey.isNotEmpty) 'X-API-Key': Env.apiKey,
      };

  /// يُرسل معرّف الجهاز إلى الخادم لتسجيله في قاعدة البيانات.
  /// يعيد true إذا نجح الإرسال (200/201).
  Future<bool> registerDevice(String deviceId) async {
    if (!Env.isConfigured) return false;

    try {
      final res = await _client
          .post(
            Uri.parse('${Env.baseUrl}/subscription/register?device_id=$deviceId'),
            headers: _headers(),
          )
          .timeout(Duration(seconds: Env.requestTimeoutSec));

      return res.statusCode == 200 || res.statusCode == 201;
    } on SocketException {
      return false;
    } on http.ClientException {
      return false;
    } catch (_) {
      return false;
    }
  }

  /// يفحص حالة الاشتراك بمعرّف الجهاز (استدعاء يدوي فقط).
  Future<SubscriptionState> checkStatus() async {
    if (!Env.isConfigured) {
      return const SubscriptionState(
        status: SubscriptionStatus.offline,
        message: 'لم تُضبط إعدادات الخادم',
      );
    }
    try {
      final deviceId = await SubscriptionCode.getOrCreate();
      final res = await _client
          .get(
            Uri.parse('${Env.baseUrl}/subscription/status?device_id=$deviceId'),
            headers: _headers(),
          )
          .timeout(Duration(seconds: Env.requestTimeoutSec));

      if (res.statusCode == 200) {
        final body = jsonDecode(res.body) as Map<String, dynamic>;
        final s = body['status']?.toString() ?? 'unknown';
        final state = SubscriptionState(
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
          subscriptionCode: body['code']?.toString(), // ✅ كود الاشتراك (يُرسل عند الموافقة)
        );
        await SubscriptionCache.save(state);
        return state;
      }
      if (res.statusCode == 404) {
        const state = SubscriptionState(
          status: SubscriptionStatus.unknown,
          message: 'لا توجد بيانات اشتراك',
        );
        await SubscriptionCache.save(state);
        return state;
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
    if (!Env.isConfigured) {
      throw Exception('لم تُضبط إعدادات الخادم');
    }
    final deviceId = await SubscriptionCode.getOrCreate();

    final res = await _client
        .get(
          Uri.parse('${Env.baseUrl}/config?device_id=$deviceId'),
          headers: _headers(),
        )
        .timeout(Duration(seconds: Env.requestTimeoutSec + 5));

    if (res.statusCode == 403) {
      throw Exception('الاشتراك غير مفعّل');
    }
    if (res.statusCode == 404) {
      throw Exception('لا توجد بيانات اشتراك لهذا الجهاز');
    }
    if (res.statusCode != 200) {
      throw Exception('فشل جلب الإعدادات (${res.statusCode})');
    }

    final body = jsonDecode(res.body) as Map<String, dynamic>;
    final encrypted = body['ciphertext'] as String;
    final ivB64 = body['iv'] as String;

    // ✅ التشفير يعتمد على device_id (لأن الخادم يشفّر بـ device_id)
    final confText = _decrypt(encrypted, ivB64, deviceId);
    return VpnConfig.fromConf(confText, name: 'subscription');
  }

  // ── AES-256-GCM ─────────────────────────────────────────────
  enc.Key _deriveKey(String deviceId) {
    final digest = sha256.convert(utf8.encode('$deviceId|${Env.sharedSecret}'));
    return enc.Key(Uint8List.fromList(digest.bytes));
  }

  String _decrypt(String ciphertextB64, String ivB64, String deviceId) {
    final key = _deriveKey(deviceId);
    final iv = enc.IV.fromBase64(ivB64);
    final encrypter = enc.Encrypter(enc.AES(key, mode: enc.AESMode.gcm));
    return encrypter.decrypt(
      enc.Encrypted.fromBase64(ciphertextB64),
      iv: iv,
    );
  }

  void dispose() => _client.close();
}
