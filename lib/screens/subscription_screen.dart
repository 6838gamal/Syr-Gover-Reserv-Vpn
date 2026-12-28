import 'package:flutter/material.dart';
import 'package:flutter/services.dart' show Clipboard, ClipboardData;
import 'package:provider/provider.dart';

import '../controllers/vpn_controller.dart';
import '../models/subscription_state.dart';
import '../services/subscription_code.dart';
import '../services/subscription_service.dart';
import '../services/whatsapp_launcher.dart';

class SubscriptionScreen extends StatefulWidget {
  const SubscriptionScreen({super.key});

  @override
  State<SubscriptionScreen> createState() => _SubscriptionScreenState();
}

class _SubscriptionScreenState extends State<SubscriptionScreen> {
  final _sub = SubscriptionService();
  SubscriptionState _state = const SubscriptionState();
  String? _code;
  bool _loading = true;
  bool _fetching = false;
  bool _sending = false;

  @override
  void initState() {
    super.initState();
    _load();
  }

  @override
  void dispose() {
    _sub.dispose();
    super.dispose();
  }

  Future<void> _load() async {
    final code = await SubscriptionCode.getOrCreate();
    if (mounted) setState(() => _code = code);
    final s = await _sub.checkStatus();
    if (mounted) {
      setState(() {
        _state = s;
        _loading = false;
      });
    }
  }

  Future<void> _refresh() async {
    setState(() => _loading = true);
    final s = await _sub.checkStatus();
    if (mounted) {
      setState(() {
        _state = s;
        _loading = false;
      });
    }
  }

  Future<void> _request() async {
    if (_sending) return;
    setState(() => _sending = true);
    final s = await _sub.requestSubscription();
    if (mounted) {
      setState(() {
        _state = s;
        _sending = false;
      });
    }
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
    final code = _code;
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

  void _copyCode() {
    final code = _code;
    if (code == null) return;
    Clipboard.setData(ClipboardData(text: code));
    ScaffoldMessenger.of(context).showSnackBar(
      const SnackBar(content: Text('تم نسخ الكود')),
    );
  }

  @override
  Widget build(BuildContext context) {
    final (color, icon, label) = switch (_state.status) {
      SubscriptionStatus.pending => (
          Colors.orange,
          Icons.hourglass_top,
          'بانتظار موافقة الإدارة',
        ),
      SubscriptionStatus.approved => (
          Colors.green,
          Icons.verified,
          'الاشتراك مفعّل',
        ),
      SubscriptionStatus.rejected => (
          Colors.red,
          Icons.block,
          'تم رفض الطلب',
        ),
      SubscriptionStatus.error => (
          Colors.redAccent,
          Icons.error_outline,
          _state.message ?? 'خطأ',
        ),
      _ => (
          Colors.blueGrey,
          Icons.key,
          'لم يُرسل طلب بعد',
        ),
    };

    return Scaffold(
      appBar: AppBar(
        title: const Text('تفاصيل الاشتراك'),
        actions: [
          IconButton(
            icon: const Icon(Icons.refresh),
            tooltip: 'تحديث الحالة',
            onPressed: _loading ? null : _refresh,
          ),
        ],
      ),
      body: _loading
          ? const Center(child: CircularProgressIndicator())
          : ListView(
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
                        Icon(icon, size: 56, color: color),
                        const SizedBox(height: 8),
                        Text(
                          label,
                          style: TextStyle(
                            fontSize: 18,
                            fontWeight: FontWeight.bold,
                            color: color,
                          ),
                        ),
                        if (_state.message != null &&
                            _state.status == SubscriptionStatus.error)
                          Padding(
                            padding: const EdgeInsets.only(top: 6),
                            child: Text(
                              _state.message!,
                              textAlign: TextAlign.center,
                              style: const TextStyle(
                                fontSize: 12,
                                color: Colors.white70,
                              ),
                            ),
                          ),
                      ],
                    ),
                  ),
                ),
                const SizedBox(height: 16),

                // ── كود الاشتراك ──────────────────────────────
                Card(
                  child: Padding(
                    padding: const EdgeInsets.all(16),
                    child: Column(
                      crossAxisAlignment: CrossAxisAlignment.start,
                      children: [
                        const Row(
                          children: [
                            Icon(Icons.key, size: 18),
                            SizedBox(width: 8),
                            Text(
                              'كود الاشتراك',
                              style: TextStyle(fontWeight: FontWeight.bold),
                            ),
                          ],
                        ),
                        const SizedBox(height: 12),
                        Row(
                          children: [
                            Expanded(
                              child: SelectableText(
                                _code ?? '—',
                                style: const TextStyle(
                                  fontSize: 18,
                                  fontWeight: FontWeight.bold,
                                  fontFamily: 'monospace',
                                  letterSpacing: 1.4,
                                ),
                              ),
                            ),
                            IconButton(
                              icon: const Icon(Icons.copy),
                              tooltip: 'نسخ',
                              onPressed: _copyCode,
                            ),
                          ],
                        ),
                        const SizedBox(height: 4),
                        const Text(
                          'هذا الكود فريد لهذا الجهاز ولا يتكرر.',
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
                ] else if (_state.status == SubscriptionStatus.pending) ...[
                  OutlinedButton.icon(
                    onPressed: _loading ? null : _refresh,
                    icon: const Icon(Icons.refresh),
                    label: const Text('تحديث الحالة'),
                    style: OutlinedButton.styleFrom(
                      padding: const EdgeInsets.symmetric(vertical: 16),
                    ),
                  ),
                  const SizedBox(height: 12),
                ] else if (_state.status == SubscriptionStatus.rejected) ...[
                  const Card(
                    child: Padding(
                      padding: EdgeInsets.all(16),
                      child: Text(
                        'تم رفض طلب الاشتراك. تواصل مع الإدارة عبر واتساب لمزيد من المعلومات.',
                        style: TextStyle(fontSize: 13, color: Colors.white70),
                      ),
                    ),
                  ),
                  const SizedBox(height: 12),
                ] else ...[
                  FilledButton.icon(
                    onPressed: _sending ? null : _request,
                    icon: _sending
                        ? const SizedBox(
                            width: 16,
                            height: 16,
                            child: CircularProgressIndicator(strokeWidth: 2),
                          )
                        : const Icon(Icons.send),
                    label: Text(
                      _sending ? 'جارٍ الإرسال...' : 'إرسال طلب الاشتراك',
                    ),
                    style: FilledButton.styleFrom(
                      padding: const EdgeInsets.symmetric(vertical: 16),
                    ),
                  ),
                  const SizedBox(height: 12),
                ],

                // ── زر واتساب ─────────────────────────────────
                FilledButton.icon(
                  onPressed: _openWhatsApp,
                  icon: const Icon(Icons.chat),
                  label: const Text('تواصل عبر واتساب لطلب الاشتراك'),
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

                // ── تواريخ ────────────────────────────────────
                if (_state.requestedAt != null || _state.approvedAt != null)
                  Card(
                    child: Padding(
                      padding: const EdgeInsets.all(16),
                      child: Column(
                        crossAxisAlignment: CrossAxisAlignment.start,
                        children: [
                          const Text(
                            'السجل الزمني',
                            style: TextStyle(fontWeight: FontWeight.bold),
                          ),
                          const SizedBox(height: 8),
                          if (_state.requestedAt != null)
                            _row('تاريخ الطلب', _state.requestedAt!),
                          if (_state.approvedAt != null)
                            _row('تاريخ الموافقة', _state.approvedAt!),
                        ],
                      ),
                    ),
                  ),
              ],
            ),
    );
  }

  Widget _row(String label, DateTime dt) {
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
