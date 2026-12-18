package io.github.yho7177.ticketrush.ticketing.payment;

import java.time.Clock;
import java.util.UUID;

import io.github.yho7177.ticketrush.ticketing.IntegrationTestSupport;
import io.github.yho7177.ticketrush.ticketing.TestFixtures;
import io.github.yho7177.ticketrush.ticketing.event.EventDtos.EventDetail;
import io.github.yho7177.ticketrush.ticketing.event.EventService;
import io.github.yho7177.ticketrush.ticketing.reservation.ReservationDtos.ReserveRequest;
import io.github.yho7177.ticketrush.ticketing.reservation.ReservationLifecycle;
import io.github.yho7177.ticketrush.ticketing.reservation.ReservationService;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;

abstract class PaymentTestSupport extends IntegrationTestSupport {

    @Autowired JdbcTemplate jdbc;
    @Autowired EventService eventService;
    @Autowired StringRedisTemplate redis;
    @Autowired Clock clock;
    @Autowired ReservationService reservationService;
    @Autowired PaymentService paymentService;
    @Autowired ReservationLifecycle lifecycle;
    @Autowired PaymentJobs jobs;
    @Autowired FakePgGateway pg;

    TestFixtures fixtures;

    @BeforeEach
    void setUpPayment() {
        fixtures = new TestFixtures(jdbc, eventService, redis, clock);
        pg.reset();
    }

    record Booking(long eventId, long gradeId, long memberId, long reservationId) {
    }

    /** 재고 quantity장 공연에 회원 n명이 1장씩 예매 */
    Booking[] book(int quantity, int n) {
        EventDetail event = fixtures.eventOnSale(quantity);
        long gradeId = event.grades().getFirst().id();
        Booking[] bookings = new Booking[n];
        int i = 0;
        for (long memberId : fixtures.members(n)) {
            long id = reservationService.reserve(event.id(), memberId, new ReserveRequest(gradeId, 1),
                    UUID.randomUUID().toString()).reservation().reservationId();
            bookings[i++] = new Booking(event.id(), gradeId, memberId, id);
        }
        return bookings;
    }

    Booking bookOne() {
        return book(10, 1)[0];
    }

    void pastDue(long reservationId) {
        // 테스트 MySQL은 UTC라 NOW()를 쓰지 않고 앱 시계(서울) 기준으로 넣는다
        jdbc.update("UPDATE reservation SET expires_at = ? WHERE id = ?",
                java.time.LocalDateTime.now(clock).minusMinutes(1), reservationId);
    }

    String reservationStatus(long reservationId) {
        return jdbc.queryForObject("SELECT status FROM reservation WHERE id = ?", String.class, reservationId);
    }

    String paymentStatus(long reservationId) {
        return jdbc.queryForObject("SELECT status FROM payment WHERE reservation_id = ?", String.class, reservationId);
    }

    int refundCount(long reservationId) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM refund f JOIN payment p ON p.id = f.payment_id "
                + "WHERE p.reservation_id = ?", Integer.class, reservationId);
    }

    long paymentId(long reservationId) {
        return jdbc.queryForObject("SELECT id FROM payment WHERE reservation_id = ?", Long.class, reservationId);
    }

    /** 재고 정합성: DB 남은 수량 = Redis, 총 − 남은 = 결제 대기 + 확정 수량 */
    void assertStockConsistent(long gradeId) {
        int total = jdbc.queryForObject("SELECT total_quantity FROM ticket_grade WHERE id = ?", Integer.class, gradeId);
        int active = jdbc.queryForObject("SELECT COALESCE(SUM(quantity), 0) FROM reservation WHERE ticket_grade_id = ? "
                + "AND status IN ('PENDING_PAYMENT', 'CONFIRMED')", Integer.class, gradeId);
        org.assertj.core.api.Assertions.assertThat(fixtures.dbRemaining(gradeId)).isEqualTo(total - active);
        org.assertj.core.api.Assertions.assertThat(fixtures.redisRemaining(gradeId)).isEqualTo(fixtures.dbRemaining(gradeId));
    }
}
