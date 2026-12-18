package io.github.yho7177.ticketrush.mockpg;

import java.time.LocalDateTime;

/**
 * PG가 기억하는 주문 하나의 상태. 주문 번호(orderId) = 가맹점의 reservationId.
 *
 * @param status PROCESSING(승인 처리 중) | APPROVED | FAILED | CANCELLED
 */
public record PgTransaction(
        long orderId,
        String pgTxId,
        long amount,
        long pgFee,
        String status,
        LocalDateTime approvedAt,
        String cancelTxId,
        LocalDateTime cancelledAt,
        String failureReason) {

    static PgTransaction processing(long orderId, long amount) {
        return new PgTransaction(orderId, null, amount, 0, "PROCESSING", null, null, null, null);
    }

    PgTransaction approved(String pgTxId, long pgFee, LocalDateTime at) {
        return new PgTransaction(orderId, pgTxId, amount, pgFee, "APPROVED", at, null, null, null);
    }

    PgTransaction failed(String reason) {
        return new PgTransaction(orderId, null, amount, 0, "FAILED", null, null, null, reason);
    }

    PgTransaction cancelled(String cancelTxId, LocalDateTime at) {
        return new PgTransaction(orderId, pgTxId, amount, pgFee, "CANCELLED", approvedAt, cancelTxId, at, null);
    }
}
