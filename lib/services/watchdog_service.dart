import 'dart:async';
import 'native_bridge.dart';

class WatchdogService {
  static Timer? _timer;

  static void start() {
    _timer?.cancel();
    _timer = Timer.periodic(const Duration(minutes: 10), (_) async {
      try {
        final running = await NativeBridge.isVpnRunning();
        final autoStart = await NativeBridge.getAutoStart();
        if (!running && autoStart) {
          await NativeBridge.startVpn();
        }
      } catch (_) {
        // التطبيق في الخلفية، لا يمكن فعل شيء — Kotlin سيتولى
      }
    });
  }

  static void stop() {
    _timer?.cancel();
    _timer = null;
  }
}
