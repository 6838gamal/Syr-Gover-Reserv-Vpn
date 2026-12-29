import 'package:flutter/material.dart';
import 'package:flutter/services.dart' show Clipboard, ClipboardData;
import 'package:provider/provider.dart';

import '../controllers/vpn_controller.dart';
import '../models/subscription_state.dart';
import '../services/device_registration_queue.dart';
import '../services/subscription_cache.dart';
import '../services/subscription_code.dart';
import '../services/subscription_service.dart';
import '../services/whatsapp_launcher.dart';
import '../widgets/time_countdown.dart';

class SubscriptionScreen extends StatefulWidget {
  const SubscriptionScreen({super.key});

  @override
  State<SubscriptionScreen> createState() => _SubscriptionScreenState();
}

class _SubscriptionScreenState extends State<SubscriptionScreen> {
  final _sub = SubscriptionService();
  late final _queue = DeviceRegistrationQueue(_sub);
  SubscriptionState _state = const SubscriptionState();
  String? _deviceId; // ✅ معرّف الجهاز (يُرسل للخادم)
  bool _loading = false;
  bool _fetching = false;
  bool _testing = false;

  @override
  void initState() {
    super.initState();
    _init();
  }

  @override
  void dispose() {
    _queue.dispose();
    _sub.dispose();
    super.dispose();
  }

  Future<void> _init() async {
    final deviceId = await SubscriptionCode.getOrCreate();
    final cached = await SubscriptionCache.load();
    if (mounted) {
      setState(() {
        _deviceId = deviceId;
        if (cached != null) _state = cached;
      });
    }

    // ✅ إرسال معرّف الجهاز إلى الخادم (مع إعادة محاولة تلقائية)
    await _queue.start(deviceId);
  }

  Future<void> _refresh() async {
    if (_loading) return;
    setState(() => _loading = true);
    final s = await _sub.checkStatus();
    if (mounted) {
      setState(() {
        _state = s;
        _loading = false;
      });
    }
  }

  /// اختبار الاتصال بالخادم — لا يعدّل الحالة المحفوظة.
  Future<void> _testConnection() async {
    if (_testing) return;
    setState(() => _testing = true);
    final s = await _sub.checkStatus();
    if (!mounted) return;
    setState(() => _testing = false);

    final ok = s.status == SubscriptionStatus.approved ||
        s.status == SubscriptionStatus.pending ||
        s.status == SubscriptionStatus.rejected ||
        s.status == SubscriptionStatus.unknown;

    final color = ok ? Colors.green : Colors.redAccent;
    final icon = ok ? Icons.check_circle : Icons.error_outline;

    final details = StringBuffer();
    details.writeln('الحالة: ${s.status.name}');
    if (s.message != null && s.message!.isNotEmpty) {
      details.writeln('الرسالة: ${s.message}');
    }
    if (s.subscriptionCode != null && s.subscriptionCode!.isNotEmpty) {
      details.writeln('كود الاشتراك: ${s.subscriptionCode}');
    }
    if (s.approvedAt != null) {
      details.writeln('تاريخ الموافقة: ${s.approvedAt}');
    }
    if (s.expiresAt != null) {
      details.writeln('تاريخ الانتهاء: ${s.expiresAt}');
    }

    await showDialog<void>(
      context: context,
      builder: (_) => AlertDialog(
        backgroundColor: const Color(0xFF1E293B),
        title: Row(
          children: [
            Icon(icon, color: color),
            const SizedBox(width: 8),
            Text(
              ok ? 'الاتصال ناجح' : 'فشل الاتصال',
              style: TextStyle(color: color, fontWeight: FontWeight.bold),
            ),
          ],
        ),
        content: SingleChildScrollView(
          child: SelectableText(
            details.toString(),
            style: const TextStyle(fontSize: 13, color: Colors.white70),
          ),
        ),
        actions: [
          TextButton(
            onPressed: () => Navigator.pop(context),
            child: const Text('إغلاق'),
          ),
        ],
      ),
    );
  }

  Future<void> _fetchConfig() async {
    if (_fetching) return;
    setState(() => _fetching = true);
    try {
      final cfg = await _sub.fetchConfig();
      final ctrl = context.read<VpnController>();
      await ctrl.store.add(cfg);
      if (!mounted) return;
      ScaffoldMessenger.of(context).showSnackBar(
        const SnackBar(content: Text('تم تنزيل الإعدادات وتفعيلها')),
      );
      Navigator.pop(context, true);
    } catch (e) {
      if (mounted) {
        ScaffoldMessenger.of(context).showSnackBar(
          SnackBar(
            content: Text('فشل جلب الإعدادات: $e'),
            backgroundColor: Colors.redAccent,
          ),
        );
      }
    } finally {
      if (mounted) setState(() => _fetching = false);
    }
  }

  Future<void> _openWhatsApp() async {
    // نرسل كود الاشتراك إن وُجد، وإلا نرسل معرّف الجهاز
    final code = _state.subscriptionCode ?? _deviceId;
    if (code == null) return;
    final ok = await WhatsAppLauncher.openWithCode(code);
    if (!ok && mounted) {
      ScaffoldMessenger.of(context).showSnackBar(
        const SnackBar(
          content: Text('تعذّر فتح واتساب — تأكد من تثبيته'),
          backgroundColor: Colors.redAccent,
        ),
      );
    }
  }

  void _copyDeviceId() {
    final id = _deviceId;
    if (id == null) return;
    Clipboard.setData(ClipboardData(text: id));
    ScaffoldMessenger.of(context).showSnackBar(
      const SnackBar(content: Text('تم نسخ معرّف الجهاز')),
    );
  }

  void _copySubscriptionCode() {
    final code = _state.subscriptionCode;
    if (code == null) return;
    Clipboard.setData(ClipboardData(text: code));
    ScaffoldMessenger.of(context).showSnackBar(
      const SnackBar(content: Text('تم نسخ كود الاشتراك')),
    );
  }

  @override
  Widget build(BuildContext context) {
    final (color, icon, label) = switch (_state.status) {
      SubscriptionStatus.approved => (
          Colors.green,
          Icons.verified,
          'الاشتراك مفعّل',
        ),
      SubscriptionStatus.pending => (
          Colors.orange,
          Icons.hourglass_top,
          'بانتظار موافقة الإدارة',
        ),
      SubscriptionStatus.rejected => (
          Colors.red,
          Icons.block,
          'تم رفض الطلب',
        ),
      SubscriptionStatus.offline => (
          Colors.blueGrey,
          Icons.cloud_off,
          'لا يوجد اتصال',
        ),
      SubscriptionStatus.error => (
          Colors.redAccent,
          Icons.error_outline,
          _state.message ?? 'خطأ',
        ),
      _ => (
          Colors.blueGrey,
          Icons.key,
          'لا توجد بيانات اشتراك',
        ),
    };

    final hasSubscriptionCode =
        _state.subscriptionCode != null && _state.subscriptionCode!.isNotEmpty;

    return Scaffold(
      appBar: AppBar(
        title: const Text('تفاصيل الاشتراك'),
        actions: [
          IconButton(
            icon: _testing
                ? const SizedBox(
                    width: 18,
                    height: 18,
                    child: CircularProgressIndicator(strokeWidth: 2),
                  )
                : const Icon(Icons.network_check),
            tooltip: 'اختبار الاتصال بالخادم',
            onPressed: _testing ? null : _testConnection,
          ),
          IconButton(
            icon: _loading
                ? const SizedBox(
                    width: 18,
                    height: 18,
                    child: CircularProgressIndicator(strokeWidth: 2),
                  )
                : const Icon(Icons.refresh),
            tooltip: 'تحديث الحالة',
            onPressed: _loading ? null : _refresh,
          ),
        ],
      ),
      body: ListView(
        padding: const EdgeInsets.all(16),
        children: [
          // ── بطاقة الحالة ──────────────────────────────
          Card(
            color: color.withOpacity(0.10),
            shape: RoundedRectangleBorder(
              borderRadius: BorderRadius.circular(16),
              side: BorderSide(color: color.withOpacity(0.4)),
            ),
            child: Padding(
              padding: const EdgeInsets.all(20),
              child: Column(
                children: [
                  if (_loading)
                    const SizedBox(
                      width: 48,
                      height: 48,
                      child: CircularProgressIndicator(strokeWidth: 3),
                    )
                  else
                    Icon(icon, size: 56, color: color),
                  const SizedBox(height: 8),
                  Text(
                    _loading ? 'جارٍ التحقق...' : label,
                    style: TextStyle(
                      fontSize: 18,
                      fontWeight: FontWeight.bold,
                      color: _loading ? Colors.white70 : color,
                    ),
                  ),
                  if (!_loading &&
                      _state.status == SubscriptionStatus.offline)
                    const Padding(
                      padding: EdgeInsets.only(top: 6),
                      child: Text(
                        'اضغط زر التحديث في الأعلى للمحاولة مجدداً',
                        textAlign: TextAlign.center,
                        style: TextStyle(
                          fontSize: 11,
                          color: Colors.white60,
                        ),
                      ),
                    ),
                ],
              ),
            ),
          ),
          const SizedBox(height: 16),

          // ── كود الاشتراك (يظهر فقط عند الموافقة) ───────
          if (hasSubscriptionCode) ...[
            Card(
              color: Colors.green.withOpacity(0.08),
              shape: RoundedRectangleBorder(
                borderRadius: BorderRadius.circular(16),
                side: BorderSide(color: Colors.green.withOpacity(0.3)),
              ),
              child: Padding(
                padding: const EdgeInsets.all(16),
                child: Column(
                  crossAxisAlignment: CrossAxisAlignment.start,
                  children: [
                    const Row(
                      children: [
                        Icon(Icons.confirmation_number,
                            size: 18, color: Colors.green),
                        SizedBox(width: 8),
                        Text(
                          'كود الاشتراك',
                          style: TextStyle(
                            fontWeight: FontWeight.bold,
                            color: Colors.green,
                          ),
                        ),
                      ],
                    ),
                    const SizedBox(height: 12),
                    Row(
                      children: [
                        Expanded(
                          child: SelectableText(
                            _state.subscriptionCode!,
                            style: const TextStyle(
                              fontSize: 18,
                              fontWeight: FontWeight.bold,
                              letterSpacing: 1.4,
                            ),
                          ),
                        ),
                        IconButton(
                          icon: const Icon(Icons.copy),
                          tooltip: 'نسخ',
                          onPressed: _copySubscriptionCode,
                        ),
                      ],
                    ),
                    const SizedBox(height: 4),
                    const Text(
                      'هذا هو كود اشتراكك — احتفظ به للرجوع إليه.',
                      style: TextStyle(
                        fontSize: 11,
                        color: Colors.white60,
                      ),
                    ),
                  ],
                ),
              ),
            ),
            const SizedBox(height: 16),
          ],

          // ── معرّف الجهاز ──────────────────────────────
          Card(
            child: Padding(
              padding: const EdgeInsets.all(16),
              child: Column(
                crossAxisAlignment: CrossAxisAlignment.start,
                children: [
                  const Row(
                    children: [
                      Icon(Icons.phone_android, size: 18),
                      SizedBox(width: 8),
                      Text(
                        'معرّف الجهاز',
                        style: TextStyle(fontWeight: FontWeight.bold),
                      ),
                    ],
                  ),
                  const SizedBox(height: 12),
                  Row(
                    children: [
                      Expanded(
                        child: SelectableText(
                          _deviceId ?? '—',
                          style: const TextStyle(
                            fontSize: 14,
                            fontWeight: FontWeight.w600,
                            letterSpacing: 0.8,
                          ),
                        ),
                      ),
                      IconButton(
                        icon: const Icon(Icons.copy),
                        tooltip: 'نسخ',
                        onPressed: _copyDeviceId,
                      ),
                    ],
                  ),
                  const SizedBox(height: 4),
                  const Text(
                    'هذا المعرّف فريد لهذا الجهاز ويُرسل تلقائياً للخادم.',
                    style: TextStyle(
                      fontSize: 11,
                      color: Colors.white60,
                    ),
                  ),
                ],
              ),
            ),
          ),
          const SizedBox(height: 16),

          // ── أزرار الإجراءات ───────────────────────────
          if (_state.status == SubscriptionStatus.approved) ...[
            FilledButton.icon(
              onPressed: _fetching ? null : _fetchConfig,
              icon: _fetching
                  ? const SizedBox(
                      width: 16,
                      height: 16,
                      child: CircularProgressIndicator(strokeWidth: 2),
                    )
                  : const Icon(Icons.download),
              label: Text(
                _fetching ? 'جارٍ التنزيل...' : 'تنزيل الإعدادات',
              ),
              style: FilledButton.styleFrom(
                padding: const EdgeInsets.symmetric(vertical: 16),
              ),
            ),
            const SizedBox(height: 12),
          ],

          // ✅ زر التحديث اليدوي
          OutlinedButton.icon(
            onPressed: _loading ? null : _refresh,
            icon: _loading
                ? const SizedBox(
                    width: 16,
                    height: 16,
                    child: CircularProgressIndicator(strokeWidth: 2),
                  )
                : const Icon(Icons.refresh),
            label: Text(_loading ? 'جارٍ التحقق...' : 'تحديث الحالة'),
            style: OutlinedButton.styleFrom(
              padding: const EdgeInsets.symmetric(vertical: 16),
            ),
          ),
          const SizedBox(height: 8),

          // ✅ زر اختبار الاتصال
          OutlinedButton.icon(
            onPressed: _testing ? null : _testConnection,
            icon: _testing
                ? const SizedBox(
                    width: 16,
                    height: 16,
                    child: CircularProgressIndicator(strokeWidth: 2),
                  )
                : const Icon(Icons.network_check),
            label: Text(_testing ? 'جارٍ الاختبار...' : 'اختبار الاتصال بالخادم'),
            style: OutlinedButton.styleFrom(
              padding: const EdgeInsets.symmetric(vertical: 16),
            ),
          ),
          const SizedBox(height: 12),

          // ✅ زر واتساب
          if (_state.status != SubscriptionStatus.approved) ...[
            FilledButton.icon(
              onPressed: _openWhatsApp,
              icon: const Icon(Icons.chat),
              label: const Text('طلب الاشتراك عبر واتساب'),
              style: FilledButton.styleFrom(
                backgroundColor: const Color(0xFF25D366),
                foregroundColor: Colors.black,
                padding: const EdgeInsets.symmetric(vertical: 16),
              ),
            ),
            const SizedBox(height: 8),
            const Center(
              child: Text(
                'سيتم فتح واتساب مع نص جاهز يحتوي كودك.',
                style: TextStyle(fontSize: 11, color: Colors.white60),
              ),
            ),
            const SizedBox(height: 24),
          ],

          // ── تواريخ + عدّاد ────────────────────────────
          if (_state.requestedAt != null ||
              _state.approvedAt != null ||
              _state.expiresAt != null)
            Card(
              child: Padding(
                padding: const EdgeInsets.all(16),
                child: Column(
                  crossAxisAlignment: CrossAxisAlignment.start,
                  children: [
                    const Text(
                      'معلومات الاشتراك',
                      style: TextStyle(fontWeight: FontWeight.bold),
                    ),
                    const SizedBox(height: 8),
                    if (_state.requestedAt != null)
                      _dateRow('تاريخ الطلب', _state.requestedAt!),
                    if (_state.approvedAt != null)
                      _dateRow('تاريخ الموافقة', _state.approvedAt!),
                    if (_state.expiresAt != null) ...[
                      _dateRow('تاريخ الانتهاء', _state.expiresAt!),
                      const SizedBox(height: 8),
                      TimeCountdown(
                        since: _state.approvedAt,
                        until: _state.expiresAt,
                      ),
                    ],
                  ],
                ),
              ),
            ),
        ],
      ),
    );
  }

  Widget _dateRow(String label, DateTime dt) {
    String two(int n) => n.toString().padLeft(2, '0');
    final s = '${dt.year}-${two(dt.month)}-${two(dt.day)} '
        '${two(dt.hour)}:${two(dt.minute)}';
    return Padding(
      padding: const EdgeInsets.symmetric(vertical: 3),
      child: Row(
        children: [
          Text(
            '$label: ',
            style: const TextStyle(fontSize: 12, color: Colors.white54),
          ),
          Text(s, style: const TextStyle(fontSize: 12)),
        ],
      ),
    );
  }
}
