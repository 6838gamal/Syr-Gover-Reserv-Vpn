import 'dart:io';

import 'package:flutter/foundation.dart' show kIsWeb;
import 'package:flutter/material.dart';
import 'package:provider/provider.dart';

import '../controllers/vpn_controller.dart';
import '../models/link_health.dart';
import '../services/background_bootstrap.dart';

class SettingsScreen extends StatefulWidget {
  const SettingsScreen({super.key});

  @override
  State<SettingsScreen> createState() => _SettingsScreenState();
}

class _SettingsScreenState extends State<SettingsScreen> {
  bool _autostart = false;
  bool _isAndroid = false;
  bool _loadingAutostart = false;
  bool _batteryIgnored = false;
  bool _loadingBattery = false;

  @override
  void initState() {
    super.initState();
    _isAndroid = !kIsWeb && Platform.isAndroid;
    if (_isAndroid) {
      // context.read في initState غير آمن — نؤجل للـ post-frame
      WidgetsBinding.instance.addPostFrameCallback((_) {
        _loadAutostart();
        _loadBatteryStatus();
      });
    }
  }

  // ============================================================
  // تحميل الحالات
  // ============================================================

  Future<void> _loadAutostart() async {
    if (!mounted) return;
    setState(() => _loadingAutostart = true);
    try {
      final ctrl = context.read<VpnController>();
      final v = await ctrl.bridge.getAutostart();
      if (mounted) setState(() => _autostart = v);
    } catch (_) {
      // تجاهل — سيبقى false
    } finally {
      if (mounted) setState(() => _loadingAutostart = false);
    }
  }

  Future<void> _loadBatteryStatus() async {
    if (!mounted) return;
    setState(() => _loadingBattery = true);
    try {
      final v = await BackgroundBootstrap.isBatteryOptimizationIgnored();
      if (mounted) setState(() => _batteryIgnored = v);
    } catch (_) {
      // تجاهل
    } finally {
      if (mounted) setState(() => _loadingBattery = false);
    }
  }

  // ============================================================
  // Actions
  // ============================================================

  Future<void> _toggleAutostart(bool v) async {
    final ctrl = context.read<VpnController>();
    // تفاؤلي: نحدّث الواجهة فوراً
    setState(() => _autostart = v);
    try {
      await ctrl.bridge.setAutostart(v);
    } catch (e) {
      if (!mounted) return;
      // رجوع عند الفشل
      setState(() => _autostart = !v);
      ScaffoldMessenger.of(context).showSnackBar(
        SnackBar(
          content: Text('فشل تغيير التشغيل التلقائي: $e'),
          backgroundColor: Colors.redAccent,
        ),
      );
    }
  }

  Future<void> _openAlwaysOn() async {
    final ctrl = context.read<VpnController>();
    try {
      await ctrl.bridge.openAlwaysOnSettings();
    } catch (_) {}
  }

  Future<void> _openBattery() async {
    try {
      await BackgroundBootstrap.requestIgnoreBatteryOptimization();
      // أعد قراءة الحالة بعد العودة من الإعدادات
      await Future.delayed(const Duration(milliseconds: 500));
      await _loadBatteryStatus();
    } catch (_) {}
  }

  /// ✅ جديد: فتح شاشة Autostart على Xiaomi/Huawei/Oppo/...
  Future<void> _openAutostart() async {
    try {
      final ok = await BackgroundBootstrap.openAutoStartSettings();
      if (!ok && mounted) {
        ScaffoldMessenger.of(context).showSnackBar(
          const SnackBar(
            content: Text(
                'لم أتمكن من فتح شاشة Autostart — افتحها يدوياً من إعدادات الجهاز'),
          ),
        );
      }
    } catch (_) {}
  }

  /// ✅ جديد: إعادة تشغيل الخدمة يدوياً
  Future<void> _restartVpn() async {
    final ctrl = context.read<VpnController>();
    try {
      // kick = إعادة اتصال (reconnect) عبر WireGuard
      await ctrl.bridge.kick();
      if (!mounted) return;
      ScaffoldMessenger.of(context).showSnackBar(
        const SnackBar(content: Text('تم إرسال طلب إعادة الاتصال')),
      );
    } catch (e) {
      if (!mounted) return;
      ScaffoldMessenger.of(context).showSnackBar(
        SnackBar(
          content: Text('فشل إعادة الاتصال: $e'),
          backgroundColor: Colors.redAccent,
        ),
      );
    }
  }

  // ============================================================
  // Build
  // ============================================================

  @override
  Widget build(BuildContext context) {
    final ctrl = context.watch<VpnController>();

    return Scaffold(
      appBar: AppBar(title: const Text('إعدادات')),
      body: ListView(
        children: [
          // ══════════════════════════════════════════════════════
          // إعدادات عامة (كل المنصات)
          // ══════════════════════════════════════════════════════
          SwitchListTile(
            title: const Text('إعادة الاتصال التلقائي'),
            subtitle: const Text('يحاول الاتصال بعد عودة الإنترنت'),
            value: ctrl.autoReconnectEnabled,
            onChanged: (v) => ctrl.autoReconnectEnabled = v,
          ),
          SwitchListTile(
            title: const Text('Kill Switch'),
            subtitle: const Text(
                'يمنع كل الترافيك عند سقوط النفق — حتى يتعافى'),
            value: ctrl.killSwitchEnabled,
            onChanged: (v) => ctrl.killSwitchEnabled = v,
          ),

          // ══════════════════════════════════════════════════════
          // إعدادات Android فقط
          // ══════════════════════════════════════════════════════
          if (_isAndroid) ...[
            const Divider(),

            // ── التشغيل التلقائي (auto_start) ────────────────
            SwitchListTile(
              title: const Text('التشغيل عند الإقلاع'),
              subtitle: const Text(
                  'يفعّل VPN تلقائياً عند إعادة تشغيل الجوال (يتطلب Always-on VPN)'),
              value: _autostart,
              onChanged: _loadingAutostart ? null : _toggleAutostart,
              secondary: _loadingAutostart
                  ? const SizedBox(
                      width: 20,
                      height: 20,
                      child: CircularProgressIndicator(strokeWidth: 2),
                    )
                  : null,
            ),

            // ── Always-On VPN ───────────────────────────────
            ListTile(
              leading: const Icon(Icons.security),
              title: const Text('Always-on VPN'),
              subtitle:
                  const Text('افتح إعدادات النظام وفعّل Always-on VPN'),
              trailing: const Icon(Icons.open_in_new),
              onTap: _openAlwaysOn,
            ),

            // ── إعفاء البطارية ───────────────────────────────
            ListTile(
              leading: Icon(
                _batteryIgnored
                    ? Icons.battery_full
                    : Icons.battery_alert,
                color: _batteryIgnored ? Colors.green : Colors.orange,
              ),
              title: const Text('إعفاء من تحسين البطارية'),
              subtitle: Text(
                _batteryIgnored
                    ? 'ممنوح — VPN سيبقى شغالاً'
                    : 'غير ممنوح — قد يقتل النظام VPN',
                style: TextStyle(
                  color: _batteryIgnored ? Colors.green : Colors.orange,
                  fontSize: 12,
                ),
              ),
              trailing: _loadingBattery
                  ? const SizedBox(
                      width: 20,
                      height: 20,
                      child: CircularProgressIndicator(strokeWidth: 2),
                    )
                  : const Icon(Icons.open_in_new),
              onTap: _loadingBattery ? null : _openBattery,
            ),

            // ── Autostart (Xiaomi/Huawei/Oppo/Vivo) ──────────
            ListTile(
              leading: const Icon(Icons.auto_mode),
              title: const Text('السماح بالتشغيل التلقائي'),
              subtitle: const Text(
                  'مطلوب على Xiaomi/Huawei/Oppo/Vivo ليبقى VPN شغالاً'),
              trailing: const Icon(Icons.open_in_new),
              onTap: _openAutostart,
            ),

            // ── إعادة تشغيل الخدمة يدوياً ─────────────────────
            ListTile(
              leading: const Icon(Icons.refresh),
              title: const Text('إعادة تشغيل الخدمة'),
              subtitle: const Text(
                  'يرسل طلب إعادة اتصال للنفق دون إغلاقه'),
              trailing: const Icon(Icons.replay),
              onTap: _restartVpn,
            ),

            // ── خطوات التشغيل الدائم ──────────────────────────
            const Padding(
              padding: EdgeInsets.all(16),
              child: Card(
                child: Padding(
                  padding: EdgeInsets.all(16),
                  child: Column(
                    crossAxisAlignment: CrossAxisAlignment.start,
                    children: [
                      Text('خطوات التشغيل الدائم على Android:',
                          style: TextStyle(fontWeight: FontWeight.bold)),
                      SizedBox(height: 8),
                      Text('1. اتصل بـ VPN مرة واحدة (لمنح الصلاحية)'),
                      Text('2. افتح إعدادات Always-on VPN من الزر أعلاه'),
                      Text('3. فعّل Always-on VPN لتطبيق My VPN'),
                      Text('4. فعّل "Block connections without VPN"'),
                      Text('5. فعّل إعفاء البطارية'),
                      Text('6. فعّل "السماح بالتشغيل التلقائي" (على Xiaomi/Huawei)'),
                      Text('7. أعد تشغيل الجوال للتأكد'),
                    ],
                  ),
                ),
              ),
            ),
          ],

          // ══════════════════════════════════════════════════════
          // Kill Switch — حالة مباشرة (للتشخيص)
          // ══════════════════════════════════════════════════════
          const Divider(),
          Padding(
            padding: const EdgeInsets.all(16),
            child: Card(
              child: ListTile(
                leading: Icon(
                  ctrl.isNetworkUntrusted
                      ? Icons.wifi_off
                      : Icons.wifi,
                  color: ctrl.isNetworkUntrusted
                      ? Colors.orange
                      : Colors.green,
                ),
                title: Text(
                  ctrl.isNetworkUntrusted
                      ? 'الشبكة غير موثوقة'
                      : 'الشبكة سليمة',
                  style: const TextStyle(fontWeight: FontWeight.bold),
                ),
                subtitle: Text(
                  'Link: ${ctrl.linkHealth.name}'
                  '${ctrl.isNetworkUntrusted ? " — التصفّح محجوب" : ""}',
                  style: const TextStyle(fontSize: 12),
                ),
              ),
            ),
          ),
        ],
      ),
    );
  }
}
