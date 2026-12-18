package io.github.yho7177.ticketrush.ticketing.reservation;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Clock;
import java.time.LocalDateTime;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

import io.github.yho7177.ticketrush.ticketing.IntegrationTestSupport;
import io.github.yho7177.ticketrush.ticketing.TestFixtures;
import io.github.yho7177.ticketrush.ticketing.common.BusinessException;
import io.github.yho7177.ticketrush.ticketing.common.ErrorCode;
import io.github.yho7177.ticketrush.ticketing.event.EventDtos.EventDetail;
import io.github.yho7177.ticketrush.ticketing.event.EventService;
import io.github.yho7177.ticketrush.ticketing.event.RedisStockRepository;
import io.github.yho7177.ticketrush.ticketing.payment.FakePgGateway;
import io.github.yho7177.ticketrush.ticketing.payment.PaymentService;
import io.github.yho7177.ticketrush.ticketing.reservation.ReservationDtos.ReservationResult;
import io.github.yho7177.ticketrush.ticketing.reservation.ReservationDtos.ReserveRequest;
import io.github.yho7177.ticketrush.ticketing.reservation.stock.StockDecreaseStrategy;
import io.github.yho7177.ticketrush.ticketing.reservation.stock.StockStrategies;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * 만료·취소·환불 뒤 다시 예매(V5, ADR 0018). 판매 중인 예매는 여전히 회원당 1건이다.
 * 전략 5개 모두 같은 규칙을 지키는지 본다.
 */
class RebookingTest extends IntegrationTestSupport {

    @Autowired ReservationService reservationService;
    @Autowired ReservationCancelService cancelService;
    @Autowired ReservationLifecycle lifecycle;
    @Autowired PaymentService paymentService;
    @Autowired FakePgGateway pg;
    @Autowired StockStrategies strategies;
    @Autowired JdbcTemplate jdbc;
    @Autowired EventService eventService;
    @Autowired StringRedisTemplate redis;
    @Autowired Clock clock;

    TestFixtures fixtures;
    long eventId;
    long gradeId;
    long memberId;

    @BeforeEach
    void setUp() {
        fixtures = new TestFixtures(jdbc, eventService, redis, clock);
        pg.reset();
        EventDetail event = fixtures.eventOnSale(10);
        eventId = event.id();
        gradeId = event.grades().getFirst().id();
        memberId = fixtures.members(1).getFirst();
    }

    private ReservationResult reserve(String key, StockDecreaseStrategy strategy) {
        return reservationService.reserve(eventId, memberId, new ReserveRequest(gradeId, 1), key, strategy);
    }

    private long reserveNew(StockDecreaseStrategy strategy) {
        ReservationResult result = reserve(UUID.randomUUID().toString(), strategy);
        assertThat(result.replayed()).isFalse();
        return result.reservation().reservationId();
    }

    private void expire(long reservationId) {
        jdbc.update("UPDATE reservation SET expires_at = ? WHERE id = ?", LocalDateTime.now(clock).minusMinutes(1), reservationId);
        assertThat(lifecycle.expire(reservationId)).isTrue();
    }

    private int rows(String status) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM reservation WHERE event_id = ? AND member_id = ? AND status = ?",
                Integer.class, eventId, memberId, status);
    }

    private void assertStock(int remaining) {
        assertThat(fixtures.dbRemaining(gradeId)).isEqualTo(remaining);
        assertThat(fixtures.redisRemaining(gradeId)).isEqualTo(remaining);
    }

    private static void assertError(Runnable call, ErrorCode code) {
        assertThatThrownBy(call::run).isInstanceOf(BusinessException.class)
                .extracting(e -> ((BusinessException) e).errorCode()).isEqualTo(code);
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"pessimistic", "optimistic", "conditional", "redisson", "redis-lua"})
    void 만료된_뒤에는_다시_예매할_수_있다(String name) {
        StockDecreaseStrategy strategy = strategies.get(name);
        String firstKey = UUID.randomUUID().toString();
        long first = reserve(firstKey, strategy).reservation().reservationId();

        // 판매 중에는 여전히 1건: 다른 키 → ALREADY_RESERVED, 같은 키 → 처음 결과
        assertError(() -> reserve(UUID.randomUUID().toString(), strategy), ErrorCode.ALREADY_RESERVED);
        assertThat(reserve(firstKey, strategy).replayed()).isTrue();

        expire(first);
        assertStock(10);
        long second = reserveNew(strategy);

        assertThat(second).isNotEqualTo(first);
        assertThat(rows("EXPIRED")).isEqualTo(1);
        assertThat(rows("PENDING_PAYMENT")).isEqualTo(1);
        assertStock(9);
        // 처음 키는 만료된 처음 예매를 그대로 돌려준다(새 예매에는 새 키)
        ReservationResult replay = reserve(firstKey, strategy);
        assertThat(replay.replayed()).isTrue();
        assertThat(replay.reservation().reservationId()).isEqualTo(first);
        // 다시 예매한 뒤에도 판매 중 1건 규칙은 그대로
        assertError(() -> reserve(UUID.randomUUID().toString(), strategy), ErrorCode.ALREADY_RESERVED);
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"pessimistic", "optimistic", "conditional", "redisson", "redis-lua"})
    void 결제_전_취소한_뒤에도_다시_예매할_수_있다(String name) {
        StockDecreaseStrategy strategy = strategies.get(name);
        long first = reserveNew(strategy);
        cancelService.cancel(first, memberId);
        assertStock(10);

        reserveNew(strategy);

        assertThat(rows("CANCELLED")).isEqualTo(1);
        assertThat(rows("PENDING_PAYMENT")).isEqualTo(1);
        assertStock(9);
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"pessimistic", "optimistic", "conditional", "redisson", "redis-lua"})
    void 만료_뒤_다시_예매를_10번_동시에_보내도_1건만_생긴다(String name) throws Exception {
        StockDecreaseStrategy strategy = strategies.get(name);
        expire(reserveNew(strategy));

        CountDownLatch ready = new CountDownLatch(10);
        CountDownLatch start = new CountDownLatch(1);
        Map<String, AtomicInteger> results = new ConcurrentHashMap<>();
        try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int i = 0; i < 10; i++) {
                executor.submit(() -> {
                    ready.countDown();
                    start.await();
                    String key;
                    try {
                        reserve(UUID.randomUUID().toString(), strategy);
                        key = "CREATED";
                    } catch (BusinessException e) {
                        key = e.errorCode().name();
                    }
                    results.computeIfAbsent(key, k -> new AtomicInteger()).incrementAndGet();
                    return null;
                });
            }
            ready.await();
            start.countDown();
        }

        assertThat(results.get("CREATED")).hasValue(1);
        assertThat(rows("PENDING_PAYMENT")).isEqualTo(1);
        assertThat(rows("EXPIRED")).isEqualTo(1);
        assertStock(9);
    }

    @Test
    void 환불한_뒤에도_다시_예매할_수_있다() {
        StockDecreaseStrategy strategy = strategies.get("redis-lua");
        long first = reserveNew(strategy);
        long paymentId = paymentService.pay(first, memberId).paymentId();
        assertError(() -> reserve(UUID.randomUUID().toString(), strategy), ErrorCode.ALREADY_RESERVED); // 확정도 판매 중

        paymentService.refund(paymentId, memberId, null);
        reserveNew(strategy);

        assertThat(rows("CANCELLED")).isEqualTo(1);
        assertThat(rows("PENDING_PAYMENT")).isEqualTo(1);
        assertStock(9);
        assertThat(redis.opsForSet().isMember(RedisStockRepository.reservedKey(eventId), Long.toString(memberId))).isTrue();
    }

    @Test
    void DB에서_판매_중인_예매는_회원당_1건만_들어간다() {
        long first = reserveNew(strategies.get("conditional"));
        String insert = """
                INSERT INTO reservation (event_id, ticket_grade_id, member_id, quantity, status, idempotency_key, created_at, expires_at)
                SELECT event_id, ticket_grade_id, member_id, 1, ?, ?, created_at, expires_at FROM reservation WHERE id = ?
                """;
        // 만료·취소 상태로는 여러 건 들어간다
        jdbc.update(insert, "EXPIRED", UUID.randomUUID().toString(), first);
        jdbc.update(insert, "CANCELLED", UUID.randomUUID().toString(), first);
        // 판매 중인 두 번째는 UNIQUE(event_id, active_member_id)에 막힌다
        assertThatThrownBy(() -> jdbc.update(insert, "CONFIRMED", UUID.randomUUID().toString(), first))
                .hasMessageContaining("uk_reservation_event_active_member");
    }
}
