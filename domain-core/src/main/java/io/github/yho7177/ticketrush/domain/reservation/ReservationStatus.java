package io.github.yho7177.ticketrush.domain.reservation;

/**
 * 예매 상태 (reservation.status, ck_reservation_status).
 * 값은 DB CHECK 제약과 같다. 바꾸면 Flyway 마이그레이션도 함께 바꾼다.
 */
public enum ReservationStatus {
    PENDING_PAYMENT,
    CONFIRMED,
    CANCELLED,
    EXPIRED
}
