package io.github.yho7177.ticketrush.ticketing.payment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.LocalDateTime;

import io.github.yho7177.ticketrush.domain.payment.PaymentStatus;
import io.github.yho7177.ticketrush.domain.reservation.ReservationStatus;
import io.github.yho7177.ticketrush.ticketing.common.BusinessException;
import io.github.yho7177.ticketrush.ticketing.common.ErrorCode;
import io.github.yho7177.ticketrush.ticketing.payment.PaymentDtos.PaymentResponse;
import io.github.yho7177.ticketrush.ticketing.payment.PaymentDtos.RefundResponse;
import io.github.yho7177.ticketrush.ticketing.reservation.ReservationCancelService;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

class PaymentFlowTest extends PaymentTestSupport {

    @Autowired ReservationCancelService cancelService;

    private static void assertError(ThrowingCallable call, ErrorCode code) {
        assertThatThrownBy(call).isInstanceOf(BusinessException.class)
                .extracting(e -> ((BusinessException) e).errorCode()).isEqualTo(code);
    }

    @Test
    void 승인되면_결제_APPROVED_예매_CONFIRMED_재고는_그대로() {
        Booking b = bookOne();

        PaymentResponse res = paymentService.pay(b.reservationId(), b.memberId());

        assertThat(res.status()).isEqualTo(PaymentStatus.APPROVED);
        assertThat(res.reservationStatus()).isEqualTo(ReservationStatus.CONFIRMED);
        assertThat(res.amount()).isEqualTo(150_000);
        assertThat(fixtures.dbRemaining(b.gradeId())).isEqualTo(9);
        assertStockConsistent(b.gradeId());
        assertError(() -> paymentService.pay(b.reservationId(), b.memberId()), ErrorCode.ALREADY_PAID);
    }

    @Test
    void 거절되면_FAILED이고_다시_결제할_수_있다() {
        Booking b = bookOne();
        pg.mode(FakePgGateway.Mode.DECLINE);

        assertError(() -> paymentService.pay(b.reservationId(), b.memberId()), ErrorCode.PAYMENT_DECLINED);
        assertThat(paymentStatus(b.reservationId())).isEqualTo("FAILED");
        assertThat(reservationStatus(b.reservationId())).isEqualTo("PENDING_PAYMENT");

        pg.mode(FakePgGateway.Mode.APPROVE);
        assertThat(paymentService.pay(b.reservationId(), b.memberId()).status()).isEqualTo(PaymentStatus.APPROVED);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM payment WHERE reservation_id = ?", Integer.class,
                b.reservationId())).isEqualTo(1);
    }

    @Test
    void 타임아웃이어도_PG가_승인했으면_조회로_확인해_APPROVED() {
        Booking b = bookOne();
        pg.mode(FakePgGateway.Mode.TIMEOUT_APPROVED);

        PaymentResponse res = paymentService.pay(b.reservationId(), b.memberId());

        assertThat(res.status()).isEqualTo(PaymentStatus.APPROVED);
        assertThat(reservationStatus(b.reservationId())).isEqualTo("CONFIRMED");
    }

    @Test
    void 타임아웃이고_PG에도_없으면_READY로_두고_복구_작업이_나중에_FAILED로_확정() {
        Booking b = bookOne();
        pg.mode(FakePgGateway.Mode.TIMEOUT_MISSING);

        PaymentResponse res = paymentService.pay(b.reservationId(), b.memberId());
        assertThat(res.status()).isEqualTo(PaymentStatus.READY);
        assertError(() -> paymentService.pay(b.reservationId(), b.memberId()), ErrorCode.PAYMENT_IN_PROGRESS);

        // 막 생긴 READY는 건드리지 않는다
        jobs.recoverPayments();
        assertThat(paymentStatus(b.reservationId())).isEqualTo("READY");

        // give-up-after(2분)보다 오래되면 PG에 거래가 없으므로 실패로 본다
        jdbc.update("UPDATE payment SET created_at = ? WHERE reservation_id = ?",
                LocalDateTime.now(clock).minusMinutes(3), b.reservationId());
        jobs.recoverPayments();
        assertThat(paymentStatus(b.reservationId())).isEqualTo("FAILED");
    }

    @Test
    void 타임아웃_뒤_복구_작업이_PG_승인을_찾아_반영한다() {
        Booking b = bookOne();
        pg.mode(FakePgGateway.Mode.TIMEOUT_MISSING);
        paymentService.pay(b.reservationId(), b.memberId());
        pg.approveDirectly(b.reservationId(), 150_000); // 늦게 처리됨
        jdbc.update("UPDATE payment SET created_at = ? WHERE reservation_id = ?",
                LocalDateTime.now(clock).minusSeconds(30), b.reservationId());

        jobs.recoverPayments();

        assertThat(paymentStatus(b.reservationId())).isEqualTo("APPROVED");
        assertThat(reservationStatus(b.reservationId())).isEqualTo("CONFIRMED");
    }

    @Test
    void 만료되면_EXPIRED이고_DB와_Redis_재고가_돌아온다() {
        Booking b = bookOne();
        pastDue(b.reservationId());

        assertThat(jobs.expireReservations()).isGreaterThanOrEqualTo(1);

        assertThat(reservationStatus(b.reservationId())).isEqualTo("EXPIRED");
        assertThat(fixtures.dbRemaining(b.gradeId())).isEqualTo(10);
        assertStockConsistent(b.gradeId());
        assertError(() -> paymentService.pay(b.reservationId(), b.memberId()), ErrorCode.RESERVATION_EXPIRED);
        assertThat(lifecycle.expire(b.reservationId())).isFalse(); // 두 번 돌려놓지 않는다
        assertThat(fixtures.dbRemaining(b.gradeId())).isEqualTo(10);
    }

    @Test
    void 기한이_지났는데_아직_만료_전이면_결제를_막는다() {
        Booking b = bookOne();
        pastDue(b.reservationId());

        assertError(() -> paymentService.pay(b.reservationId(), b.memberId()), ErrorCode.RESERVATION_EXPIRED);
        assertThat(pg.approveCalls).hasValue(0);
    }

    @Test
    void 결제_전_취소는_재고를_돌려놓고_다시_취소해도_같은_결과() {
        Booking b = bookOne();

        assertThat(cancelService.cancel(b.reservationId(), b.memberId()).status()).isEqualTo(ReservationStatus.CANCELLED);
        assertThat(cancelService.cancel(b.reservationId(), b.memberId()).status()).isEqualTo(ReservationStatus.CANCELLED);

        assertThat(fixtures.dbRemaining(b.gradeId())).isEqualTo(10);
        assertStockConsistent(b.gradeId());
        assertError(() -> paymentService.pay(b.reservationId(), b.memberId()), ErrorCode.RESERVATION_NOT_PAYABLE);
    }

    @Test
    void 결제한_예매는_취소가_아니라_환불로() {
        Booking b = bookOne();
        paymentService.pay(b.reservationId(), b.memberId());

        assertError(() -> cancelService.cancel(b.reservationId(), b.memberId()), ErrorCode.RESERVATION_NOT_CANCELLABLE);
    }

    @Test
    void 결제_처리_중에는_취소할_수_없다() {
        Booking b = bookOne();
        pg.mode(FakePgGateway.Mode.TIMEOUT_MISSING);
        paymentService.pay(b.reservationId(), b.memberId());

        assertError(() -> cancelService.cancel(b.reservationId(), b.memberId()), ErrorCode.PAYMENT_IN_PROGRESS);
    }

    @Test
    void 환불하면_PG_취소_뒤_refund를_남기고_재고를_돌려놓는다() {
        Booking b = bookOne();
        long paymentId = paymentService.pay(b.reservationId(), b.memberId()).paymentId();

        RefundResponse refund = paymentService.refund(paymentId, b.memberId(), "단순 변심");
        RefundResponse again = paymentService.refund(paymentId, b.memberId(), "단순 변심");

        assertThat(again.refundId()).isEqualTo(refund.refundId());
        assertThat(refund.amount()).isEqualTo(150_000);
        assertThat(refund.pgRefundTxId()).startsWith("pgc_");
        assertThat(paymentStatus(b.reservationId())).isEqualTo("CANCELLED");
        assertThat(reservationStatus(b.reservationId())).isEqualTo("CANCELLED");
        assertThat(refundCount(b.reservationId())).isEqualTo(1);
        assertThat(fixtures.dbRemaining(b.gradeId())).isEqualTo(10);
        assertStockConsistent(b.gradeId());
    }

    @Test
    void PG_취소가_실패하면_refund를_남기지_않는다() {
        Booking b = bookOne();
        long paymentId = paymentService.pay(b.reservationId(), b.memberId()).paymentId();
        pg.unavailable(true);

        assertError(() -> paymentService.refund(paymentId, b.memberId(), null), ErrorCode.PG_UNAVAILABLE);

        assertThat(refundCount(b.reservationId())).isZero();
        assertThat(paymentStatus(b.reservationId())).isEqualTo("APPROVED");
        assertThat(reservationStatus(b.reservationId())).isEqualTo("CONFIRMED");
    }

    @Test
    void 공연이_시작하면_환불할_수_없다() {
        Booking b = bookOne();
        long paymentId = paymentService.pay(b.reservationId(), b.memberId()).paymentId();
        jdbc.update("UPDATE event SET starts_at = ? WHERE id = ?", LocalDateTime.now(clock).minusMinutes(1), b.eventId());

        assertError(() -> paymentService.refund(paymentId, b.memberId(), null), ErrorCode.REFUND_PERIOD_OVER);
    }

    @Test
    void 남의_예매는_결제할_수_없다() {
        Booking b = bookOne();
        assertError(() -> paymentService.pay(b.reservationId(), b.memberId() + 100_000), ErrorCode.RESERVATION_NOT_FOUND);
    }
}
