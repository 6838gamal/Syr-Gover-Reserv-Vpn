import 'dart:async';

import 'package:flutter/material.dart';

/// يعرض "كم مضى" و"كم بقي" باليوم/الساعة/الدقيقة/الثانية.
/// - [since]: لحساب "مضى" (مثل بداية الاتصال أو الموافقة)
/// - [until]: لحساب "بقي" (مثل انتهاء صلاحية الاشتراك)
class TimeCountdown extends StatefulWidget {
  final DateTime? since;
  final DateTime? until;
  final bool showElapsed;
  final bool showRemaining;
  final TextStyle? labelStyle;
  final TextStyle? valueStyle;

  const TimeCountdown({
    super.key,
    this.since,
    this.until,
    this.showElapsed = true,
    this.showRemaining = true,
    this.labelStyle,
    this.valueStyle,
  });

  @override
  State<TimeCountdown> createState() => _TimeCountdownState();
}

class _TimeCountdownState extends State<TimeCountdown> {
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

  static String _fmt(Duration d) {
    final neg = d.isNegative;
    final a = d.abs();
    final days = a.inDays;
    final hours = a.inHours % 24;
    final mins = a.inMinutes % 60;
    final secs = a.inSeconds % 60;
    String two(int n) => n.toString().padLeft(2, '0');
    final s = '${two(days)}ي ${two(hours)}:${two(mins)}:${two(secs)}';
    return neg ? '-$s' : s;
  }

  @override
  Widget build(BuildContext context) {
    final now = DateTime.now();
    final elapsed = widget.since != null ? now.difference(widget.since!) : null;
    final remaining =
        widget.until != null ? widget.until!.difference(now) : null;

    final labelStyle = widget.labelStyle ??
        const TextStyle(fontSize: 11, color: Colors.white54);
    final valueStyle = widget.valueStyle ??
        const TextStyle(
          fontSize: 13,
          color: Colors.white70,
          fontFeatures: [FontFeature.tabularFigures()],
        );

    return Column(
      crossAxisAlignment: CrossAxisAlignment.start,
      children: [
        if (widget.showElapsed && elapsed != null)
          Row(
            children: [
              const Icon(Icons.timer_outlined,
                  size: 14, color: Colors.white54),
              const SizedBox(width: 6),
              Text('مضى: ', style: labelStyle),
              Text(_fmt(elapsed), style: valueStyle),
            ],
          ),
        if (widget.showRemaining && remaining != null) ...[
          if (widget.showElapsed) const SizedBox(height: 4),
          Row(
            children: [
              const Icon(Icons.hourglass_bottom,
                  size: 14, color: Colors.white54),
              const SizedBox(width: 6),
              Text('بقي: ', style: labelStyle),
              Text(
                remaining.isNegative ? 'انتهى' : _fmt(remaining),
                style: valueStyle.copyWith(
                  color: remaining.isNegative
                      ? Colors.redAccent
                      : (remaining.inDays < 1
                          ? Colors.orangeAccent
                          : Colors.white70),
                ),
              ),
            ],
          ),
        ],
      ],
    );
  }
}
