enum SubscriptionStatus {
  unknown,    // لم يُفحص بعد
  pending,    // أُرسل الطلب بانتظار الموافقة
  approved,   // تمت الموافقة — الإعدادات متاحة
  rejected,   // رُفض الطلب
  error,      // خطأ شبكة/خادم
}

class SubscriptionState {
  final SubscriptionStatus status;
  final String? message;
  final DateTime? requestedAt;
  final DateTime? approvedAt;

  const SubscriptionState({
    this.status = SubscriptionStatus.unknown,
    this.message,
    this.requestedAt,
    this.approvedAt,
  });

  SubscriptionState copyWith({
    SubscriptionStatus? status,
    String? message,
    DateTime? requestedAt,
    DateTime? approvedAt,
  }) =>
      SubscriptionState(
        status: status ?? this.status,
        message: message ?? this.message,
        requestedAt: requestedAt ?? this.requestedAt,
        approvedAt: approvedAt ?? this.approvedAt,
      );
}
