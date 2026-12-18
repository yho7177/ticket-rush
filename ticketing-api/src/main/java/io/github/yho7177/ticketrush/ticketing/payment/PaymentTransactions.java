package io.github.yho7177.ticketrush.ticketing.payment;

import java.time.Clock;
import java.time.LocalDateTime;
import java.util.Optional;

import io.github.yho7177.ticketrush.ticketing.common.BusinessException;
import io.github.yho7177.ticketrush.ticketing.common.ErrorCode;
import io.github.yho7177.ticketrush.ticketing.reservation.ReservationLifecycle;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/**
 * 결제의 DB 단계. PG 호출은 트랜잭션 밖(PaymentService)에서 하고, 여기서는 짧은 트랜잭션으로 상태만 바꾼다.
 * PG 응답을 기다리는 동안 커넥션·락을 잡고 있지 않기 위해서다.
 */
@Component
class PaymentTransactions {

    /** 승인 반영 결과 */
    enum ApplyOutcome {
        /** 이번에 반영했고 예매도 확정 */
        CONFIRMED,
        /** 응답·웹훅 중 다른 쪽이 먼저 반영했다 */
        ALREADY_APPLIED,
        /** 승인은 반영했지만 예매가 이미 만료·취소됐다 → PG 취소가 필요하다 */
        NEEDS_CANCEL
    }

    private final PaymentRepository payments;
    private final RefundRepository refunds;
    private final ReservationLifecycle lifecycle;
    private final Clock clock;

    PaymentTransactions(PaymentRepository payments, RefundRepository refunds, ReservationLifecycle lifecycle, Clock clock) {
        this.payments = payments;
        this.refunds = refunds;
        this.lifecycle = lifecycle;
        this.clock = clock;
    }

    /**
     * READY 결제를 만든다. 거절됐던 결제는 같은 행을 READY로 되돌린다.
     * 같은 예매에 동시에 두 결제가 들어오면 uk_payment_reservation이 하나를 막는다(호출자가 PAYMENT_IN_PROGRESS로 바꾼다).
     */
    @Transactional
    public Payment startOrRetry(long reservationId, long amount) {
        LocalDateTime now = LocalDateTime.now(clock);
        Optional<Payment> existing = payments.findByReservationId(reservationId);
        if (existing.isEmpty()) {
            return payments.saveAndFlush(Payment.ready(reservationId, amount, now));
        }
        Payment p = existing.get();
        switch (p.getStatus()) {
            case READY -> throw new BusinessException(ErrorCode.PAYMENT_IN_PROGRESS);
            case APPROVED -> throw new BusinessException(ErrorCode.ALREADY_PAID);
            case CANCELLED -> throw new BusinessException(ErrorCode.RESERVATION_NOT_PAYABLE);
            case FAILED -> {
                if (payments.retryIfFailed(p.getId(), amount, now) == 0) {
                    throw new BusinessException(ErrorCode.PAYMENT_IN_PROGRESS);
                }
                return payments.findById(p.getId()).orElseThrow();
            }
        }
        throw new IllegalStateException("알 수 없는 결제 상태: " + p.getStatus());
    }

    /**
     * 승인 반영. 응답과 웹훅이 둘 다 와도 WHERE status = 'READY' 조건부 UPDATE라 먼저 온 쪽만 1행을 얻는다.
     * 같은 트랜잭션에서 예매를 PENDING_PAYMENT → CONFIRMED로 바꾼다. 만료가 먼저 이겼으면 NEEDS_CANCEL.
     */
    @Transactional
    public ApplyOutcome applyApproval(long paymentId, String pgTxId, LocalDateTime approvedAt) {
        if (payments.approveIfReady(paymentId, pgTxId, approvedAt) == 0) {
            return ApplyOutcome.ALREADY_APPLIED;
        }
        Payment p = payments.findById(paymentId).orElseThrow();
        return lifecycle.confirm(p.getReservationId()) ? ApplyOutcome.CONFIRMED : ApplyOutcome.NEEDS_CANCEL;
    }

    @Transactional
    public boolean fail(long paymentId) {
        return payments.failIfReady(paymentId) == 1;
    }

    /** 자동 취소(예매가 죽은 승인 결제). 재고는 만료·취소 때 이미 돌려놨으므로 건드리지 않는다. */
    @Transactional
    public boolean markAutoCancelled(long paymentId, LocalDateTime cancelledAt) {
        return payments.cancelIfApproved(paymentId, cancelledAt) == 1;
    }

    /**
     * PG 취소가 성공한 뒤의 환불 기록. 결제 APPROVED → CANCELLED에 이긴 쪽만 refund를 남기고 예매를 취소(재고 반환)한다.
     * 진 쪽(동시 환불)은 먼저 남은 refund를 돌려받는다.
     */
    @Transactional
    public Refund recordRefund(Payment p, PgGateway.CancelResult cancel, String reason) {
        if (payments.cancelIfApproved(p.getId(), cancel.cancelledAt()) == 1) {
            lifecycle.cancelConfirmed(p.getReservationId());
            return refunds.saveAndFlush(Refund.of(p.getId(), p.getAmount(), cancel.cancelTxId(), reason, cancel.cancelledAt()));
        }
        return refunds.findFirstByPaymentId(p.getId())
                .orElseThrow(() -> new BusinessException(ErrorCode.PAYMENT_NOT_REFUNDABLE));
    }
}
