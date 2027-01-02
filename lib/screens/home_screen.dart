import 'dart:async';
import 'dart:ui' show FontFeature;

import 'package:flutter/material.dart';
import 'package:provider/provider.dart';

import '../controllers/vpn_controller.dart';
import '../models/subscription_state.dart';
import '../models/vpn_config.dart';
import '../models/vpn_state.dart';
import '../services/subscription_code.dart';
import '../services/subscription_service.dart';
import 'logs_screen.dart';
import 'settings_screen.dart';
import 'subscription_screen.dart';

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
    final s = await _sub.checkStatus();
    if (mounted) setState(() => _subState = s);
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

  Future<void> _refreshSubscription() async {
    final s = await _sub.checkStatus();
    if (mounted) setState(() => _subState = s);
  }

  Future<void> _loadConfigs() async {
    final ctrl = context.read<VpnController>();
    try {
      final list = await ctrl.store.loadAll().timeout(
            const Duration(seconds: 5),
          );

      // ✅ اقرأ selectedConfig من الجسر
      VpnConfig? selectedFromBridge;
      try {
        selectedFromBridge = await ctrl.bridge.getSelectedConfig();
      } catch (_) {}

      if (!mounted) return;
      setState(() {
        _configs = list;
        if (selectedFromBridge != null) {
          final idx = list.indexWhere((c) => c.name == selectedFromBridge!.name);
          _selected =
              idx >= 0 ? list[idx] : (list.isNotEmpty ? list.first : null);
        } else if (_selected != null) {
          final idx = list.indexWhere((c) => c.name == _selected!.name);
          _selected =
              idx >= 0 ? list[idx] : (list.isNotEmpty ? list.first : null);
        } else {
          _selected = list.isNotEmpty ? list.first : null;
        }
        _loading = false;
      });

      // ✅ احفظ selectedConfig تلقائيًا (حتى لو اختير تلقائيًا)
      if (_selected != null) {
        try {
          await ctrl.bridge.saveSelectedConfig(_selected!);
        } catch (_) {}
      }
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
        final msg = ctrl.state.errorMessage ?? 'تعذّر الاتصال — حاول مرة أخرى';
        ScaffoldMessenger.of(context).showSnackBar(
          SnackBar(
            content: Text(msg),
            backgroundColor: Colors.redAccent,
            duration: const Duration(seconds: 6),
            action: SnackBarAction(
              label: 'السجل',
              textColor: Colors.white,
              onPressed: _openLogs,
            ),
          ),
        );
      }
    }
  }

  Future<void> _openSettings() async {
    await Navigator.push(
      context,
      MaterialPageRoute(builder: (_) => const SettingsScreen()),
    );
  }

  Future<void> _openSubscription() async {
    final result = await Navigator.push<bool>(
      context,
      MaterialPageRoute(builder: (_) => const SubscriptionScreen()),
    );
    if (result == true) {
      await _loadConfigs();
    }
    await _refreshSubscription();
  }

  void _openLogs() {
    Navigator.push(
      context,
      MaterialPageRoute(builder: (_) => const LogsScreen()),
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
        title: const Text('SY VPN'),
        actions: [
          IconButton(
            icon: const Icon(Icons.receipt_long),
            tooltip: 'السجل',
            onPressed: _openLogs,
          ),
          IconButton(
            icon: const Icon(Icons.settings),
            tooltip: 'الإعدادات',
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
                  _SubscriptionBar(
                    state: _subState,
                    onTap: _openSubscription,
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
          padding: const EdgeInsets.all(20),
          child: Column(
            children: [
              const Icon(Icons.vpn_lock, size: 40),
              const SizedBox(height: 8),
              const Text('لا توجد إعدادات بعد'),
              const SizedBox(height: 6),
              const Text(
                'افتح "تفاصيل الاشتراك" لطلب التفعيل وتنزيل الإعدادات.',
                style: TextStyle(fontSize: 12, color: Colors.white70),
                textAlign: TextAlign.center,
              ),
              const SizedBox(height: 12),
              OutlinedButton.icon(
                onPressed: _openSubscription,
                icon: const Icon(Icons.workspace_premium),
                label: const Text('تفاصيل الاشتراك'),
              ),
            ],
          ),
        ),
      );
    }

    return DropdownButtonFormField<VpnConfig>(
      value: _selected,
      decoration: const InputDecoration(
        labelText: 'الإعدادات النشطة',
        border: OutlineInputBorder(),
        prefixIcon: Icon(Icons.list),
      ),
      items: _configs
          .map((c) => DropdownMenuItem(value: c, child: Text(c.name)))
          .toList(),
      onChanged: enabled
          ? (c) async {
              setState(() => _selected = c);
              if (c != null) {
                try {
                  await context
                      .read<VpnController>()
                      .bridge
                      .saveSelectedConfig(c);
                } catch (_) {}
              }
            }
          : null,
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
// شريط الاشتراك
// -----------------------------------------------------------------------------
class _SubscriptionBar extends StatelessWidget {
  final SubscriptionState state;
  final VoidCallback onTap;

  const _SubscriptionBar({required this.state, required this.onTap});

  @override
  Widget build(BuildContext context) {
    final (color, icon, text) = switch (state.status) {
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
          'غير متصل — اضغط للتفاصيل',
        ),
      SubscriptionStatus.error => (
          Colors.redAccent,
          Icons.error_outline,
          'تعذّر التحقق — اضغط للتفاصيل',
        ),
      _ => (
          Colors.blueGrey,
          Icons.workspace_premium,
          'طلب اشتراك SY VPN',
        ),
    };

    return Material(
      color: color.withOpacity(0.12),
      child: InkWell(
        onTap: onTap,
        child: Padding(
          padding: const EdgeInsets.symmetric(horizontal: 16, vertical: 12),
          child: Row(
            children: [
              Icon(icon, color: color, size: 18),
              const SizedBox(width: 8),
              Expanded(
                child: Text(
                  text,
                  style: TextStyle(color: color, fontWeight: FontWeight.bold),
                ),
              ),
              const Icon(Icons.chevron_left, size: 18, color: Colors.white54),
            ],
          ),
        ),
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
        '${two(d.inDays)}ي ${two(d.inHours % 24)}:${two(d.inMinutes % 60)}:${two(d.inSeconds % 60)}';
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
