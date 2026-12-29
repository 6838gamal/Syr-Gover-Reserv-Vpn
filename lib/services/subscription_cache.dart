import 'dart:convert';

import 'package:shared_preferences/shared_preferences.dart';

import '../models/subscription_state.dart';

/// يحفظ آخر حالة اشتراك معروفة محلياً لعرضها فوراً دون انتظار الشبكة.
class SubscriptionCache {
  static const _key = 'subscription_cache_v1';

  static Future<void> save(SubscriptionState s) async {
    final prefs = await SharedPreferences.getInstance();
    final map = {
      'status': s.status.name,
      'message': s.message,
      'requestedAt': s.requestedAt?.toIso8601String(),
      'approvedAt': s.approvedAt?.toIso8601String(),
      'expiresAt': s.expiresAt?.toIso8601String(),
      'subscriptionCode': s.subscriptionCode, // ✅ كود الاشتراك (يُولّده الخادم)
    };
    await prefs.setString(_key, jsonEncode(map));
  }

  static Future<SubscriptionState?> load() async {
    final prefs = await SharedPreferences.getInstance();
    final raw = prefs.getString(_key);
    if (raw == null || raw.isEmpty) return null;
    try {
      final m = jsonDecode(raw) as Map<String, dynamic>;
      final statusName = m['status']?.toString() ?? 'unknown';
      return SubscriptionState(
        status: SubscriptionStatus.values.firstWhere(
          (e) => e.name == statusName,
          orElse: () => SubscriptionStatus.unknown,
        ),
        message: m['message']?.toString(),
        requestedAt: m['requestedAt'] != null
            ? DateTime.tryParse(m['requestedAt'].toString())
            : null,
        approvedAt: m['approvedAt'] != null
            ? DateTime.tryParse(m['approvedAt'].toString())
            : null,
        expiresAt: m['expiresAt'] != null
            ? DateTime.tryParse(m['expiresAt'].toString())
            : null,
        subscriptionCode: m['subscriptionCode']?.toString(), // ✅ جديد
      );
    } catch (_) {
      return null;
    }
  }

  static Future<void> clear() async {
    final prefs = await SharedPreferences.getInstance();
    await prefs.remove(_key);
  }
}
