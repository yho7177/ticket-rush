package io.github.yho7177.ticketrush.ticketing.payment;

import java.time.Clock;
import java.time.LocalDateTime;
import java.util.Optional;

import io.github.yho7177.ticketrush.domain.payment.PaymentStatus;
import io.github.yho7177.ticketrush.domain.reservation.ReservationStatus;
import io.github.yho7177.ticketrush.ticketing.common.BusinessException;
import io.github.yho7177.ticketrush.ticketing.common.ErrorCode;
import io.github.yho7177.ticketrush.ticketing.event.Event;
import io.github.yho7177.ticketrush.ticketing.event.EventRepository;
import io.github.yho7177.ticketrush.ticketing.event.TicketGradeRepository;
import io.github.yho7177.ticketrush.ticketing.payment.PaymentDtos.PaymentResponse;
import io.github.yho7177.ticketrush.ticketing.payment.PaymentDtos.PgWebhook;
import io.github.yho7177.ticketrush.ticketing.payment.PaymentDtos.RefundResponse;
import io.github.yho7177.ticketrush.ticketing.payment.PaymentTransactions.ApplyOutcome;
import io.github.yho7177.ticketrush.ticketing.payment.PgGateway.ApproveResult;
import io.github.yho7177.ticketrush.ticketing.payment.PgGateway.PgTransactionView;
import io.github.yho7177.ticketrush.ticketing.reservation.Reservation;
import io.github.yho7177.ticketrush.ticketing.reservation.ReservationRepository;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;

/**
 * 결제·환불. 흐름: READY 저장(짧은 트랜잭션) → PG 승인 요청(트랜잭션 밖) → 결과 반영(짧은 트랜잭션).
 * <ul>
 *   <li>응답과 웹훅 중 먼저 온 쪽만 반영된다(조건부 UPDATE).</li>
 *   <li>타임아웃이면 실패로 단정하지 않고 PG 조회로 확인한다. 그래도 모르면 READY로 두고 복구 작업이 확정한다.</li>
 *   <li>승인됐는데 예매가 이미 만료·취소됐으면 PG에 자동 취소한다.</li>
 * </ul>
 */
@Service
public class PaymentService {

    private static final Logger log = LoggerFactory.getLogger(PaymentService.class);

    private final ReservationRepository reservations;
    private final EventRepository events;
    private final TicketGradeRepository grades;
    private final PaymentRepository payments;
    private final RefundRepository refunds;
    private final PaymentTransactions tx;
    private final PgGateway pg;
    private final MeterRegistry meters;
    private final Clock clock;

    public PaymentService(ReservationRepository reservations, EventRepository events, TicketGradeRepository grades,
                          PaymentRepository payments, RefundRepository refunds, PaymentTransactions tx, PgGateway pg, MeterRegistry meters,
                          Clock clock) {
        this.reservations = reservations;
        this.events = events;
        this.grades = grades;
        this.payments = payments;
        this.refunds = refunds;
        this.tx = tx;
        this.pg = pg;
        this.meters = meters;
        this.clock = clock;
    }

    public PaymentResponse pay(long reservationId, long memberId) {
        Reservation r = ownedReservation(reservationId, memberId);
        if (r.getStatus() == ReservationStatus.CONFIRMED) {
            throw new BusinessException(ErrorCode.ALREADY_PAID);
        }
        if (r.getStatus() == ReservationStatus.EXPIRED
                || (r.getStatus() == ReservationStatus.PENDING_PAYMENT && !r.getExpiresAt().isAfter(LocalDateTime.now(clock)))) {
            throw new BusinessException(ErrorCode.RESERVATION_EXPIRED);
        }
        if (r.getStatus() != ReservationStatus.PENDING_PAYMENT) {
            throw new BusinessException(ErrorCode.RESERVATION_NOT_PAYABLE);
        }
        long amount = grades.findById(r.getTicketGradeId()).orElseThrow().getPrice() * r.getQuantity();

        Payment payment;
        try {
            payment = tx.startOrRetry(reservationId, amount);
        } catch (DataIntegrityViolationException e) {
            throw new BusinessException(ErrorCode.PAYMENT_IN_PROGRESS);
        }

        ApproveResult result = pg.approve(reservationId, amount);
        count("approve", result.getClass().getSimpleName());
        switch (result) {
            case ApproveResult.Approved a -> apply(payment.getId(), a.pgTxId(), a.approvedAt());
            case ApproveResult.Declined d -> {
                tx.fail(payment.getId());
                throw new BusinessException(ErrorCode.PAYMENT_DECLINED);
            }
            // 중복(이미 처리 중·승인)·모름(타임아웃): PG에 물어서 확정한다
            case ApproveResult.Duplicate d -> resolveByLookup(payment);
            case ApproveResult.Unknown u -> {
                log.info("PG 승인 결과 모름 reservationId={} ({}), 조회로 확인", reservationId, u.cause());
                resolveByLookup(payment);
            }
        }
        return current(reservationId);
    }

    /** 결제 상태 조회(READY 이후 결과 확인용) */
    public PaymentResponse find(long reservationId, long memberId) {
        ownedReservation(reservationId, memberId);
        return current(reservationId);
    }

    /** PG 웹훅. 응답보다 먼저 와도, 두 번 와도 한 번만 반영된다. */
    public ApplyOutcome webhook(PgWebhook hook) {
        Payment p = payments.findByReservationId(hook.orderId())
                .orElseThrow(() -> new BusinessException(ErrorCode.PAYMENT_NOT_FOUND));
        if (p.getAmount() != hook.amount()) {
            // 금액이 다르면 반영하지 않는다. 다음 날 대사가 AMOUNT_MISMATCH로 잡는다
            log.error("웹훅 금액 불일치 paymentId={} ours={} pg={}", p.getId(), p.getAmount(), hook.amount());
            throw new BusinessException(ErrorCode.INVALID_REQUEST);
        }
        ApplyOutcome outcome = apply(p.getId(), hook.pgTxId(), hook.approvedAt());
        count("webhook", outcome.name());
        return outcome;
    }

    /**
     * 전액 환불. PG 취소가 성공한 뒤에만 refund를 남긴다. 같은 결제에 환불이 동시에 와도 refund는 1건이다
     * (PG 취소는 멱등, DB는 APPROVED → CANCELLED 조건부 UPDATE).
     */
    public RefundResponse refund(long paymentId, long memberId, String reason) {
        Payment p = payments.findById(paymentId).orElseThrow(() -> new BusinessException(ErrorCode.PAYMENT_NOT_FOUND));
        Reservation r = ownedReservation(p.getReservationId(), memberId);
        if (p.getStatus() != PaymentStatus.APPROVED || r.getStatus() != ReservationStatus.CONFIRMED) {
            // 이미 환불됐으면 그 결과를 돌려준다(멱등). 자동 취소된 결제·결제 전 예매는 환불 대상이 아니다
            return refunds.findFirstByPaymentId(paymentId).map(RefundResponse::of)
                    .orElseThrow(() -> new BusinessException(ErrorCode.PAYMENT_NOT_REFUNDABLE));
        }
        Event event = events.findById(r.getEventId()).orElseThrow();
        if (!event.getStartsAt().isAfter(LocalDateTime.now(clock))) {
            throw new BusinessException(ErrorCode.REFUND_PERIOD_OVER);
        }
        PgGateway.CancelResult cancel;
        try {
            cancel = pg.cancel(p.getPgTxId());
        } catch (PgGateway.PgUnavailableException e) {
            throw new BusinessException(ErrorCode.PG_UNAVAILABLE);
        } catch (PgGateway.PgRejectedException e) {
            throw new BusinessException(ErrorCode.PAYMENT_NOT_REFUNDABLE);
        }
        Refund refund = tx.recordRefund(p, cancel, reason);
        count("refund", "REFUNDED");
        return RefundResponse.of(refund);
    }

    /** 승인 반영 + (만료가 먼저였다면) 자동 취소 */
    ApplyOutcome apply(long paymentId, String pgTxId, LocalDateTime approvedAt) {
        ApplyOutcome outcome = tx.applyApproval(paymentId, pgTxId, approvedAt);
        if (outcome == ApplyOutcome.NEEDS_CANCEL) {
            cancelAtPg(payments.findById(paymentId).orElseThrow());
        }
        return outcome;
    }

    /**
     * 예매가 만료·취소된 승인 결제를 PG에서 취소한다. PG 오류면 APPROVED로 남겨 두고 복구 작업이 다시 시도한다.
     *
     * @return 취소했으면 true
     */
    boolean cancelAtPg(Payment p) {
        try {
            PgGateway.CancelResult cancel = pg.cancel(p.getPgTxId());
            boolean cancelled = tx.markAutoCancelled(p.getId(), cancel.cancelledAt());
            if (cancelled) {
                log.info("만료·취소된 예매의 결제 자동 취소 paymentId={} reservationId={}", p.getId(), p.getReservationId());
                count("auto-cancel", "CANCELLED");
            }
            return cancelled;
        } catch (RuntimeException e) {
            log.warn("자동 취소 실패 paymentId={} (복구 작업이 다시 시도): {}", p.getId(), e.getMessage());
            count("auto-cancel", "FAILED");
            return false;
        }
    }

    /**
     * PG 조회로 READY 결제를 확정한다. 승인 → 반영, 거절 → FAILED, 아직 모름 → READY 유지.
     *
     * @param giveUpIfMissing PG에 거래가 없을 때 실패로 볼지(복구 작업에서 충분히 오래 지난 경우)
     */
    void resolveByLookup(Payment p, boolean giveUpIfMissing) {
        Optional<PgTransactionView> view;
        try {
            view = pg.find(p.getReservationId());
        } catch (PgGateway.PgUnavailableException e) {
            log.info("PG 조회 실패 paymentId={}, READY 유지: {}", p.getId(), e.getMessage());
            return;
        }
        if (view.isEmpty()) {
            if (giveUpIfMissing) {
                tx.fail(p.getId());
            }
            return;
        }
        PgTransactionView v = view.get();
        switch (v.status()) {
            case "APPROVED", "CANCELLED" -> apply(p.getId(), v.pgTxId(), v.approvedAt());
            case "FAILED" -> tx.fail(p.getId());
            default -> { /* PROCESSING: 아직 처리 중 */ }
        }
    }

    private void resolveByLookup(Payment p) {
        resolveByLookup(p, false);
    }

    private PaymentResponse current(long reservationId) {
        Payment p = payments.findByReservationId(reservationId)
                .orElseThrow(() -> new BusinessException(ErrorCode.PAYMENT_NOT_FOUND));
        Reservation r = reservations.findById(reservationId).orElseThrow();
        if (p.getStatus() == PaymentStatus.CANCELLED && r.getStatus() != ReservationStatus.CANCELLED) {
            throw new BusinessException(ErrorCode.PAYMENT_CANCELLED_EXPIRED);
        }
        if (p.getStatus() == PaymentStatus.FAILED) {
            throw new BusinessException(ErrorCode.PAYMENT_DECLINED);
        }
        return new PaymentResponse(p.getId(), reservationId, p.getAmount(), p.getStatus(), p.getPgTxId(),
                p.getApprovedAt(), r.getStatus());
    }

    private Reservation ownedReservation(long reservationId, long memberId) {
        return reservations.findById(reservationId)
                .filter(r -> r.getMemberId() == memberId)
                .orElseThrow(() -> new BusinessException(ErrorCode.RESERVATION_NOT_FOUND));
    }

    private void count(String step, String result) {
        meters.counter("ticketing.payment.results", "step", step, "result", result).increment();
    }
}
