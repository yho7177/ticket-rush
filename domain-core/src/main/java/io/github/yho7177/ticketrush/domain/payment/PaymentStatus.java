package io.github.yho7177.ticketrush.domain.payment;

/**
 * 결제 상태 (payment.status, ck_payment_status).
 * 값은 DB CHECK 제약과 같다. 바꾸면 Flyway 마이그레이션도 함께 바꾼다.
 */
public enum PaymentStatus {
    READY,
    APPROVED,
    FAILED,
    CANCELLED
}
