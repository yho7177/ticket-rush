package io.github.yho7177.ticketrush.ticketing.payment;

import java.time.LocalDateTime;

import io.github.yho7177.ticketrush.domain.payment.PaymentStatus;
import io.github.yho7177.ticketrush.domain.reservation.ReservationStatus;

public final class PaymentDtos {

    private PaymentDtos() {
    }

    /** status가 READY면 PG 결과를 아직 모른다(타임아웃). 잠시 뒤 GET으로 다시 본다. */
    public record PaymentResponse(long paymentId, long reservationId, long amount, PaymentStatus status,
                                  String pgTxId, LocalDateTime approvedAt, ReservationStatus reservationStatus) {
    }

    public record RefundRequest(String reason) {
    }

    public record RefundResponse(long refundId, long paymentId, long amount, String pgRefundTxId,
                                 LocalDateTime refundedAt) {
        static RefundResponse of(Refund r) {
            return new RefundResponse(r.getId(), r.getPaymentId(), r.getAmount(), r.getPgRefundTxId(), r.getRefundedAt());
        }
    }

    /** mock-pg가 보내는 승인 웹훅 */
    public record PgWebhook(String type, long orderId, String pgTxId, long amount, LocalDateTime approvedAt) {
    }
}
