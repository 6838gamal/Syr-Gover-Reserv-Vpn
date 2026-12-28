import 'dart:async';

import 'package:flutter/material.dart';
import 'package:flutter/services.dart' show Clipboard, ClipboardData;
import 'package:provider/provider.dart';

import '../controllers/vpn_controller.dart';
import '../models/subscription_state.dart';
import '../models/vpn_config.dart';
import '../models/vpn_state.dart';
import '../services/subscription_code.dart';
import '../services/subscription_service.dart';
import 'import_screen.dart';
import 'logs_screen.dart';
import 'settings_screen.dart';

class HomeScreen extends StatefulWidget {
  const HomeScreen({super.key});

  @override
  State<HomeScreen> createState() => _HomeScreenState();
}

class _HomeScreenState extends State<HomeScreen> with WidgetsBindingObserver {
  List<VpnConfig> _configs = [];
  VpnConfig? _selected;
  bool _loading = true;

  final _sub = SubscriptionService();
  SubscriptionState _subState = const SubscriptionState();
  String? _code;
  bool _fetching = false;

  @override
  void initState() {
    super.initState();
    WidgetsBinding.instance.addObserver(this);
    WidgetsBinding.instance.addPostFrameCallback((_) async {
      await _loadConfigs();
      if (!mounted) return;
      final ctrl = context.read<VpnController>();
      await ctrl.refreshState();
      await _initSubscription();
    });
  }

  Future<void> _initSubscription() async {
    final code = await SubscriptionCode.getOrCreate();
    if (mounted) setState(() => _code = code);
    await _refreshSubscription();
  }

  Future<void> _refreshSubscription() async {
    final s = await _sub.checkStatus();
    if (mounted) setState(() => _subState = s);
  }

  Future<void> _requestSubscription() async {
    setState(() => _subState = const SubscriptionState(
          status: SubscriptionStatus.pending,
          message: 'جارٍ الإرسال...',
        ));
    final s = await _sub.requestSubscription();
    if (mounted) setState(() => _subState = s);
  }

  Future<void> _fetchConfigFromServer() async {
    if (_fetching) return;
    setState(() => _fetching = true);
    try {
      final cfg = await _sub.fetchConfig();
      final ctrl = context.read<VpnController>();
      await ctrl.store.add(cfg);
      await _loadConfigs();
      if (!mounted) return;
      setState(() {
        final idx = _configs.indexWhere((c) => c.name == cfg.name);
        if (idx >= 0) _selected = _configs[idx];
      });
      ScaffoldMessenger.of(context).showSnackBar(
        const SnackBar(content: Text('تم تنزيل الإعدادات وتفعيلها')),
      );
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

  @override
  void dispose() {
    WidgetsBinding.instance.removeObserver(this);
    _sub.dispose();
    super.dispose();
  }

  @override
  void didChangeAppLifecycleState(AppLifecycleState state) {
    if (state == AppLifecycleState.resumed) {
      context.read<VpnController>().refreshState();
      _refreshSubscription();
    }
  }

  Future<void> _loadConfigs() async {
    final ctrl = context.read<VpnController>();
    try {
      final list = await ctrl.store.loadAll().timeout(
            const Duration(seconds: 5),
          );
      if (!mounted) return;
      setState(() {
        _configs = list;
        if (_selected != null) {
          final idx = list.indexWhere((c) => c.name == _selected!.name);
          _selected =
              idx >= 0 ? list[idx] : (list.isNotEmpty ? list.first : null);
        } else {
          _selected = list.isNotEmpty ? list.first : null;
        }
        _loading = false;
      });
    } catch (e) {
      if (!mounted) return;
      setState(() => _loading = false);
    }
  }

  Future<void> _toggle() async {
    final ctrl = context.read<VpnController>();
    final st = ctrl.state.status;

    if (st == VpnStatus.connected) {
      await ctrl.disconnect();
      return;
    }

    if ((st == VpnStatus.disconnected || st == VpnStatus.error) &&
        _selected != null) {
      final ok = await ctrl.connect(_selected!);
      if (!ok && mounted) {
        final msg = ctrl.state.errorMessage ?? 'تعذّر الاتصال';
        ScaffoldMessenger.of(context).showSnackBar(
          SnackBar(
            content: Text(msg),
            backgroundColor: Colors.redAccent,
            action: SnackBarAction(
              label: 'السجل',
              textColor: Colors.white,
              onPressed: () => _openLogs(),
            ),
          ),
        );
      }
    }
  }

  Future<void> _openImport() async {
    await Navigator.push(
      context,
      MaterialPageRoute(builder: (_) => const ImportScreen()),
    );
    await _loadConfigs();
  }

  Future<void> _openSettings() async {
    await Navigator.push(
      context,
      MaterialPageRoute(builder: (_) => const SettingsScreen()),
    );
  }

  void _openLogs() {
    Navigator.push(
      context,
      MaterialPageRoute(builder: (_) => const LogsScreen()),
    );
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
    final ctrl = context.watch<VpnController>();
    final state = ctrl.state;
    final busy = state.status == VpnStatus.connecting ||
        state.status == VpnStatus.disconnecting;

    return Scaffold(
      appBar: AppBar(
        title: const Text('My VPN'),
        actions: [
          IconButton(
            icon: const Icon(Icons.receipt_long),
            tooltip: 'سجل الاتصال',
            onPressed: _openLogs,
          ),
          IconButton(
            icon: const Icon(Icons.add),
            tooltip: 'استيراد يدوي (احتياطي)',
            onPressed: _openImport,
          ),
          IconButton(
            icon: Icon(
              ctrl.autoReconnectEnabled ? Icons.sync : Icons.sync_disabled,
            ),
            tooltip: ctrl.autoReconnectEnabled
                ? 'إعادة الاتصال التلقائي: مفعّل'
                : 'إعادة الاتصال التلقائي: متوقف',
            onPressed: () {
              ctrl.autoReconnectEnabled = !ctrl.autoReconnectEnabled;
            },
          ),
          IconButton(
            icon: const Icon(Icons.settings),
            tooltip: 'إعدادات',
            onPressed: _openSettings,
          ),
        ],
      ),
      body: _loading
          ? const Center(child: CircularProgressIndicator())
          : Column(
              children: [
                if (ctrl.isNetworkUntrusted)
                  Container(
                    width: double.infinity,
                    color: Colors.orange.shade900,
                    padding: const EdgeInsets.symmetric(
                        vertical: 10, horizontal: 16),
                    child: const Row(
                      children: [
                        Icon(Icons.wifi_off, color: Colors.white),
                        SizedBox(width: 10),
                        Expanded(
                          child: Text(
                            'الشبكة غير موثوقة — التصفّح محجوب حتى يتم التحقق من الاتصال',
                            style:
                                TextStyle(color: Colors.white, fontSize: 13),
                          ),
                        ),
                      ],
                    ),
                  ),

                if (_code != null)
                  _SubscriptionBanner(
                    code: _code!,
                    state: _subState,
                    fetching: _fetching,
                    onCopy: _copyCode,
                    onRetry: _refreshSubscription,
                    onRequest: _requestSubscription,
                    onFetch: _fetchConfigFromServer,
                  ),

                Expanded(
                  child: Padding(
                    padding: const EdgeInsets.all(20),
                    child: Column(
                      crossAxisAlignment: CrossAxisAlignment.stretch,
                      children: [
                        _StatusCard(state: state),
                        const SizedBox(height: 20),
                        _buildConfigPicker(enabled: !busy),
                        const SizedBox(height: 16),
                        if (_selected != null) _buildDetails(_selected!),
                        const Spacer(),
                        _buildMainButton(state, busy),
                      ],
                    ),
                  ),
                ),
              ],
            ),
    );
  }

  Widget _buildConfigPicker({required bool enabled}) {
    if (_configs.isEmpty) {
      return Card(
        child: Padding(
          padding: const EdgeInsets.all(16),
          child: Column(
            children: [
              const Icon(Icons.info_outline, size: 40),
              const SizedBox(height: 8),
              const Text('لا توجد إعدادات بعد'),
              const SizedBox(height: 4),
              const Text(
                'اطلب اشتراكاً من الأعلى، أو استورد ملف .conf يدوياً',
                style: TextStyle(fontSize: 12, color: Colors.white70),
                textAlign: TextAlign.center,
              ),
              const SizedBox(height: 12),
              OutlinedButton.icon(
                onPressed: _openImport,
                icon: const Icon(Icons.upload_file),
                label: const Text('استيراد يدوي'),
              ),
            ],
          ),
        ),
      );
    }

    return DropdownButtonFormField<VpnConfig>(
      value: _selected,
      decoration: const InputDecoration(
        labelText: 'اختر الإعدادات',
        border: OutlineInputBorder(),
        prefixIcon: Icon(Icons.list),
      ),
      items: _configs
          .map((c) => DropdownMenuItem(value: c, child: Text(c.name)))
          .toList(),
      onChanged: enabled ? (c) => setState(() => _selected = c) : null,
    );
  }

  Widget _buildDetails(VpnConfig c) {
    return Card(
      child: Padding(
        padding: const EdgeInsets.all(12),
        child: Column(
          crossAxisAlignment: CrossAxisAlignment.start,
          children: [
            _detailRow(Icons.dns, 'Endpoint', c.endpoint),
            _detailRow(Icons.lan, 'Address', c.address),
            _detailRow(Icons.public, 'DNS', c.dns),
            _detailRow(Icons.speed, 'MTU', '${c.mtu}'),
            _detailRow(Icons.timer, 'Keepalive', '${c.persistentKeepalive}s'),
            _detailRow(Icons.vpn_key, 'Allowed IPs', c.allowedIps),
          ],
        ),
      ),
    );
  }

  Widget _detailRow(IconData icon, String label, String value) {
    return Padding(
      padding: const EdgeInsets.symmetric(vertical: 4),
      child: Row(
        children: [
          Icon(icon, size: 16, color: Colors.white54),
          const SizedBox(width: 8),
          Text('$label: ',
              style: const TextStyle(fontSize: 12, color: Colors.white54)),
          Expanded(
            child: Text(
              value,
              style: const TextStyle(fontSize: 12),
              overflow: TextOverflow.ellipsis,
            ),
          ),
        ],
      ),
    );
  }

  Widget _buildMainButton(VpnState state, bool busy) {
    final connected = state.status == VpnStatus.connected;
    final noConfig = _selected == null;
    final label = connected
        ? 'قطع الاتصال'
        : (busy
            ? (state.status == VpnStatus.connecting
                ? 'جارٍ الاتصال...'
                : 'جارٍ القطع...')
            : 'اتصال');

    return FilledButton.icon(
      onPressed: (busy || (noConfig && !connected)) ? null : _toggle,
      icon: Icon(
        connected
            ? Icons.stop
            : (busy ? Icons.hourglass_top : Icons.play_arrow),
      ),
      label: Text(label, style: const TextStyle(fontSize: 16)),
      style: FilledButton.styleFrom(
        padding: const EdgeInsets.symmetric(vertical: 18),
        backgroundColor: connected ? Colors.redAccent : null,
      ),
    );
  }
}

// -----------------------------------------------------------------------------
// بانر الاشتراك
// -----------------------------------------------------------------------------
class _SubscriptionBanner extends StatelessWidget {
  final String code;
  final SubscriptionState state;
  final bool fetching;
  final VoidCallback onCopy;
  final VoidCallback onRetry;
  final VoidCallback onRequest;
  final VoidCallback onFetch;

  const _SubscriptionBanner({
    required this.code,
    required this.state,
    required this.fetching,
    required this.onCopy,
    required this.onRetry,
    required this.onRequest,
    required this.onFetch,
  });

  @override
  Widget build(BuildContext context) {
    final (color, icon, label) = switch (state.status) {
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
          state.message ?? 'خطأ',
        ),
      _ => (
          Colors.blueGrey,
          Icons.key,
          'كود الاشتراك الخاص بك',
        ),
    };

    return Container(
      width: double.infinity,
      color: color.withOpacity(0.12),
      padding: const EdgeInsets.fromLTRB(12, 10, 12, 10),
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.start,
        children: [
          Row(
            children: [
              Icon(icon, color: color, size: 18),
              const SizedBox(width: 8),
              Expanded(
                child: Text(
                  label,
                  style: TextStyle(color: color, fontWeight: FontWeight.bold),
                ),
              ),
              if (state.status != SubscriptionStatus.approved &&
                  state.status != SubscriptionStatus.pending)
                TextButton(
                  onPressed: onRetry,
                  child: const Text('تحديث'),
                ),
            ],
          ),
          const SizedBox(height: 6),
          Row(
            children: [
              Expanded(
                child: SelectableText(
                  code,
                  style: const TextStyle(
                    fontSize: 15,
                    fontWeight: FontWeight.bold,
                    fontFamily: 'monospace',
                    letterSpacing: 1.2,
                  ),
                ),
              ),
              IconButton(
                icon: const Icon(Icons.copy, size: 18),
                tooltip: 'نسخ الكود',
                onPressed: onCopy,
              ),
            ],
          ),
          const Text(
            'أرسل هذا الكود إلى الإدارة لتفعيل اشتراكك',
            style: TextStyle(fontSize: 11, color: Colors.white60),
          ),
          const SizedBox(height: 8),
          if (state.status == SubscriptionStatus.approved)
            FilledButton.icon(
              onPressed: fetching ? null : onFetch,
              icon: fetching
                  ? const SizedBox(
                      width: 16,
                      height: 16,
                      child: CircularProgressIndicator(strokeWidth: 2),
                    )
                  : const Icon(Icons.download),
              label: Text(fetching ? 'جارٍ التنزيل...' : 'تنزيل الإعدادات'),
            )
          else if (state.status == SubscriptionStatus.pending)
            OutlinedButton.icon(
              onPressed: onRetry,
              icon: const Icon(Icons.refresh),
              label: const Text('تحديث الحالة'),
            )
          else if (state.status == SubscriptionStatus.rejected)
            const SizedBox.shrink()
          else
            FilledButton.icon(
              onPressed: onRequest,
              icon: const Icon(Icons.send),
              label: const Text('إرسال طلب الاشتراك'),
            ),
        ],
      ),
    );
  }
}

// -----------------------------------------------------------------------------
// بطاقة الحالة
// -----------------------------------------------------------------------------
class _StatusCard extends StatelessWidget {
  final VpnState state;
  const _StatusCard({required this.state});

  @override
  Widget build(BuildContext context) {
    final (color, label, icon) = switch (state.status) {
      VpnStatus.connected => (Colors.green, 'متصل', Icons.shield),
      VpnStatus.connecting => (
          Colors.orange,
          'جارٍ الاتصال...',
          Icons.hourglass_top
        ),
      VpnStatus.disconnecting => (
          Colors.orange,
          'جارٍ القطع...',
          Icons.hourglass_bottom
        ),
      VpnStatus.error => (Colors.red, 'خطأ', Icons.error),
      VpnStatus.disconnected => (
          Colors.grey,
          'غير متصل',
          Icons.shield_outlined
        ),
    };

    return Card(
      color: color.withOpacity(0.08),
      shape: RoundedRectangleBorder(
        borderRadius: BorderRadius.circular(16),
        side: BorderSide(color: color.withOpacity(0.3)),
      ),
      child: Padding(
        padding: const EdgeInsets.all(24),
        child: Column(
          children: [
            Icon(icon, size: 64, color: color),
            const SizedBox(height: 8),
            Text(
              label,
              style: TextStyle(
                fontSize: 22,
                color: color,
                fontWeight: FontWeight.bold,
              ),
            ),
            if (state.activeConfigName != null &&
                state.status == VpnStatus.connected) ...[
              const SizedBox(height: 4),
              Text(
                state.activeConfigName!,
                style: const TextStyle(fontSize: 12, color: Colors.white70),
              ),
            ],
            if (state.status == VpnStatus.connected &&
                state.connectedSince != null) ...[
              const SizedBox(height: 6),
              _ConnectedTimer(since: state.connectedSince!),
            ],
            if (state.errorMessage != null) ...[
              const SizedBox(height: 8),
              Text(
                state.errorMessage!,
                textAlign: TextAlign.center,
                style: const TextStyle(color: Colors.redAccent, fontSize: 12),
              ),
            ],
          ],
        ),
      ),
    );
  }
}

// -----------------------------------------------------------------------------
// مؤقت المدة الحية
// -----------------------------------------------------------------------------
class _ConnectedTimer extends StatefulWidget {
  final DateTime since;
  const _ConnectedTimer({required this.since});

  @override
  State<_ConnectedTimer> createState() => _ConnectedTimerState();
}

class _ConnectedTimerState extends State<_ConnectedTimer> {
  Timer? _t;

  @override
  void initState() {
    super.initState();
    _t = Timer.periodic(const Duration(seconds: 1), (_) {
      if (mounted) setState(() {});
    });
  }

  @override
  void dispose() {
    _t?.cancel();
    super.dispose();
  }

  @override
  Widget build(BuildContext context) {
    final d = DateTime.now().difference(widget.since);
    String two(int n) => n.toString().padLeft(2, '0');
    final txt =
        '${two(d.inHours)}:${two(d.inMinutes % 60)}:${two(d.inSeconds % 60)}';
    return Row(
      mainAxisAlignment: MainAxisAlignment.center,
      children: [
        const Icon(Icons.timer_outlined, size: 14, color: Colors.white54),
        const SizedBox(width: 4),
        Text(
          txt,
          style: const TextStyle(
            fontSize: 13,
            color: Colors.white70,
            fontFeatures: [FontFeature.tabularFigures()],
          ),
        ),
      ],
    );
  }
}
