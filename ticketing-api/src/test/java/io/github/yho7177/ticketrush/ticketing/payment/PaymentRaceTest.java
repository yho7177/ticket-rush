package io.github.yho7177.ticketrush.ticketing.payment;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

import io.github.yho7177.ticketrush.ticketing.common.BusinessException;
import io.github.yho7177.ticketrush.ticketing.payment.PaymentDtos.PgWebhook;
import io.github.yho7177.ticketrush.ticketing.payment.PgGateway.PgTransactionView;
import org.junit.jupiter.api.Test;

/** 경합: 웹훅 중복, 웹훅과 만료, 환불과 만료, 동시 환불. 끝나면 재고가 정확히 한 번만 움직였는지 본다. */
class PaymentRaceTest extends PaymentTestSupport {

    /** 작업들을 가상 스레드에서 동시에 출발시키고, 결과 이름별 건수를 돌려준다. */
    private static Map<String, Integer> race(List<java.util.concurrent.Callable<Object>> tasks) throws Exception {
        CountDownLatch ready = new CountDownLatch(tasks.size());
        CountDownLatch start = new CountDownLatch(1);
        Map<String, AtomicInteger> counts = new ConcurrentHashMap<>();
        try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
            for (var task : tasks) {
                executor.submit(() -> {
                    ready.countDown();
                    start.await();
                    String key;
                    try {
                        Object r = task.call();
                        key = r == null ? "ok" : r.toString();
                    } catch (BusinessException e) {
                        key = e.errorCode().name();
                    } catch (Exception e) {
                        key = e.getClass().getSimpleName() + ": " + e.getMessage();
                    }
                    counts.computeIfAbsent(key, k -> new AtomicInteger()).incrementAndGet();
                    return null;
                });
            }
            ready.await();
            start.countDown();
        }
        Map<String, Integer> result = new ConcurrentHashMap<>();
        counts.forEach((k, v) -> result.put(k, v.get()));
        return result;
    }

    /** 결제를 READY로 만들어 두고(요청이 PG에 안 닿은 타임아웃), PG에서는 승인된 상태를 만든다. */
    private PgWebhook readyThenApprovedAtPg(Booking b) {
        pg.mode(FakePgGateway.Mode.TIMEOUT_MISSING);
        paymentService.pay(b.reservationId(), b.memberId());
        PgTransactionView tx = pg.approveDirectly(b.reservationId(), 150_000);
        return new PgWebhook("PAYMENT_APPROVED", b.reservationId(), tx.pgTxId(), 150_000, tx.approvedAt());
    }

    @Test
    void 같은_웹훅이_10번_동시에_와도_한_번만_반영된다() throws Exception {
        Booking b = bookOne();
        PgWebhook hook = readyThenApprovedAtPg(b);

        List<java.util.concurrent.Callable<Object>> tasks = new ArrayList<>();
        for (int i = 0; i < 10; i++) {
            tasks.add(() -> paymentService.webhook(hook));
        }
        Map<String, Integer> result = race(tasks);

        assertThat(result).containsEntry("CONFIRMED", 1).containsEntry("ALREADY_APPLIED", 9);
        assertThat(paymentStatus(b.reservationId())).isEqualTo("APPROVED");
        assertThat(reservationStatus(b.reservationId())).isEqualTo("CONFIRMED");
        assertStockConsistent(b.gradeId());
    }

    @Test
    void 결제_응답과_웹훅이_함께_와도_한_번만_반영된다() throws Exception {
        Booking b = bookOne();
        PgWebhook hook = readyThenApprovedAtPg(b);
        long paymentId = paymentId(b.reservationId());

        Map<String, Integer> result = race(List.of(
                () -> paymentService.apply(paymentId, hook.pgTxId(), hook.approvedAt()), // 늦게 온 응답
                () -> paymentService.webhook(hook)));

        assertThat(result).containsEntry("CONFIRMED", 1).containsEntry("ALREADY_APPLIED", 1);
    }

    @Test
    void 웹훅과_만료가_동시에_오면_한쪽만_이기고_재고는_정확히_한_번_움직인다() throws Exception {
        int n = 40;
        Booking[] bookings = book(n, n);
        List<PgWebhook> hooks = new ArrayList<>();
        for (Booking b : bookings) {
            hooks.add(readyThenApprovedAtPg(b));
            pastDue(b.reservationId());
        }

        List<java.util.concurrent.Callable<Object>> tasks = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            PgWebhook hook = hooks.get(i);
            long reservationId = bookings[i].reservationId();
            tasks.add(() -> "webhook-" + paymentService.webhook(hook));
            tasks.add(() -> "expire-" + lifecycle.expire(reservationId));
        }
        Map<String, Integer> result = race(tasks);
        System.out.println("[웹훅 vs 만료] " + result);

        int confirmed = 0;
        int expired = 0;
        for (Booking b : bookings) {
            String reservation = reservationStatus(b.reservationId());
            String payment = paymentStatus(b.reservationId());
            if (reservation.equals("CONFIRMED")) {
                // 결제가 이겼다: 만료는 0행
                assertThat(payment).isEqualTo("APPROVED");
                confirmed++;
            } else {
                // 만료가 이겼다: 승인은 반영됐지만 예매가 죽었으므로 PG에서 자동 취소
                assertThat(reservation).isEqualTo("EXPIRED");
                assertThat(payment).isEqualTo("CANCELLED");
                assertThat(refundCount(b.reservationId())).isZero();
                expired++;
            }
        }
        assertThat(confirmed + expired).isEqualTo(n);
        assertThat(pg.cancelledAtPg()).isEqualTo(expired);
        assertThat(result.getOrDefault("expire-true", 0)).isEqualTo(expired);
        assertThat(fixtures.dbRemaining(bookings[0].gradeId())).isEqualTo(n - confirmed);
        assertStockConsistent(bookings[0].gradeId());
    }

    @Test
    void 같은_결제에_환불이_5번_동시에_와도_refund는_1건_재고는_1번() throws Exception {
        Booking b = bookOne();
        long paymentId = paymentService.pay(b.reservationId(), b.memberId()).paymentId();

        List<java.util.concurrent.Callable<Object>> tasks = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            tasks.add(() -> paymentService.refund(paymentId, b.memberId(), "동시").refundId());
        }
        Map<String, Integer> result = race(tasks);

        assertThat(result).hasSize(1); // 모두 같은 refundId
        assertThat(refundCount(b.reservationId())).isEqualTo(1);
        assertThat(fixtures.dbRemaining(b.gradeId())).isEqualTo(10);
        assertStockConsistent(b.gradeId());
    }

    @Test
    void 확정된_예매는_환불_중에_만료가_돌아도_건드리지_않는다() throws Exception {
        Booking b = bookOne();
        long paymentId = paymentService.pay(b.reservationId(), b.memberId()).paymentId();
        pastDue(b.reservationId()); // 결제 기한은 지났지만 이미 CONFIRMED

        Map<String, Integer> result = race(List.of(
                () -> "refund-" + paymentService.refund(paymentId, b.memberId(), null).refundId(),
                () -> "expire-" + lifecycle.expire(b.reservationId()),
                () -> "job-" + jobs.expireReservations()));

        assertThat(result).containsEntry("expire-false", 1);
        assertThat(reservationStatus(b.reservationId())).isEqualTo("CANCELLED");
        assertThat(refundCount(b.reservationId())).isEqualTo(1);
        assertThat(fixtures.dbRemaining(b.gradeId())).isEqualTo(10);
        assertStockConsistent(b.gradeId());
    }

    @Test
    void 만료된_예매의_늦은_승인과_환불_요청이_겹쳐도_돈은_한_번_돌려주고_재고는_한_번() throws Exception {
        Booking b = bookOne();
        PgWebhook hook = readyThenApprovedAtPg(b);
        pastDue(b.reservationId());
        assertThat(lifecycle.expire(b.reservationId())).isTrue(); // 만료가 먼저: 재고 반환
        long paymentId = paymentId(b.reservationId());

        Map<String, Integer> result = race(List.of(
                () -> "webhook-" + paymentService.webhook(hook),
                () -> paymentService.refund(paymentId, b.memberId(), null)));
        System.out.println("[늦은 승인 vs 환불] " + result);

        assertThat(result).containsEntry("webhook-NEEDS_CANCEL", 1).containsEntry("PAYMENT_NOT_REFUNDABLE", 1);
        assertThat(paymentStatus(b.reservationId())).isEqualTo("CANCELLED");
        assertThat(reservationStatus(b.reservationId())).isEqualTo("EXPIRED");
        assertThat(refundCount(b.reservationId())).isZero();
        assertThat(pg.cancelledAtPg()).isEqualTo(1);
        assertThat(fixtures.dbRemaining(b.gradeId())).isEqualTo(10);
        assertStockConsistent(b.gradeId());
    }

    @Test
    void 자동_취소가_PG_오류로_실패해도_복구_작업이_다시_취소한다() {
        Booking b = bookOne();
        PgWebhook hook = readyThenApprovedAtPg(b);
        pastDue(b.reservationId());
        lifecycle.expire(b.reservationId());
        pg.unavailable(true);

        paymentService.webhook(hook);
        assertThat(paymentStatus(b.reservationId())).isEqualTo("APPROVED"); // 돈은 아직 PG에 있다

        pg.unavailable(false);
        jobs.recoverPayments();
        assertThat(paymentStatus(b.reservationId())).isEqualTo("CANCELLED");
        assertThat(pg.cancelledAtPg()).isEqualTo(1);
        assertStockConsistent(b.gradeId());
    }
}
