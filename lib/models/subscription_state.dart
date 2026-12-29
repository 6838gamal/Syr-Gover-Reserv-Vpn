enum SubscriptionStatus {
  unknown,    // لم يُفحص بعد
  offline,    // لا يوجد اتصال — لا نعرف الحالة
  pending,    // أُرسل الطلب بانتظار الموافقة
  approved,   // تمت الموافقة — الإعدادات متاحة
  rejected,   // رُفض الطلب
  error,      // خطأ خادم
}

class SubscriptionState {
  final SubscriptionStatus status;
  final String? message;
  final DateTime? requestedAt;
  final DateTime? approvedAt;
  final DateTime? expiresAt;        // ✅ صلاحية الاشتراك (إن وُجدت)
  final String? subscriptionCode;   // ✅ كود الاشتراك (يُولّده الخادم عند الموافقة)

  const SubscriptionState({
    this.status = SubscriptionStatus.unknown,
    this.message,
    this.requestedAt,
    this.approvedAt,
    this.expiresAt,
    this.subscriptionCode,
  });

  SubscriptionState copyWith({
    SubscriptionStatus? status,
    String? message,
    DateTime? requestedAt,
    DateTime? approvedAt,
    DateTime? expiresAt,
    String? subscriptionCode,
  }) =>
      SubscriptionState(
        status: status ?? this.status,
        message: message ?? this.message,
        requestedAt: requestedAt ?? this.requestedAt,
        approvedAt: approvedAt ?? this.approvedAt,
        expiresAt: expiresAt ?? this.expiresAt,
        subscriptionCode: subscriptionCode ?? this.subscriptionCode,
      );
}
