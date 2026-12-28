/// متغيرات البيئة — تُمرّر وقت البناء عبر --dart-define
/// (من GitHub Secrets في CI).
///
/// مثال محلي:
/// flutter run \
///   --dart-define=SUBSCRIPTION_BASE_URL=https://api.example.com \
///   --dart-define=SUBSCRIPTION_SHARED_SECRET=xxxxxxxx
class Env {
  static const String baseUrl = String.fromEnvironment(
    'SUBSCRIPTION_BASE_URL',
    defaultValue: '',
  );

  static const String sharedSecret = String.fromEnvironment(
    'SUBSCRIPTION_SHARED_SECRET',
    defaultValue: '',
  );

  static const int requestTimeoutSec = int.fromEnvironment(
    'SUBSCRIPTION_TIMEOUT_SEC',
    defaultValue: 15,
  );

  /// هل الإعدادات مُمرّرة؟ (للتحقق عند الحاجة)
  static bool get isConfigured =>
      baseUrl.isNotEmpty && sharedSecret.isNotEmpty;
}
