package io.github.yho7177.ticketrush.ticketing.reservation;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Clock;
import java.util.List;
import java.util.UUID;

import io.github.yho7177.ticketrush.ticketing.IntegrationTestSupport;
import io.github.yho7177.ticketrush.ticketing.TestFixtures;
import io.github.yho7177.ticketrush.ticketing.event.EventDtos.EventDetail;
import io.github.yho7177.ticketrush.ticketing.event.EventService;
import io.github.yho7177.ticketrush.ticketing.reservation.ReservationDtos.ReserveRequest;
import io.github.yho7177.ticketrush.ticketing.reservation.stock.StockDecreaseStrategy;
import io.github.yho7177.ticketrush.ticketing.reservation.stock.StockStrategies;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * 같은 테스트로 재고 차감 전략 5개를 검증한다.
 * 1,000개 요청을 가상 스레드에 올려 CountDownLatch로 한 번에 출발시킨다.
 */
class StockConcurrencyTest extends IntegrationTestSupport {

    private static final int STOCK = 100;
    private static final int REQUESTS = 1_000;

    @Autowired ReservationService reservationService;
    @Autowired StockStrategies strategies;
    @Autowired JdbcTemplate jdbc;
    @Autowired EventService eventService;
    @Autowired StringRedisTemplate redis;
    @Autowired Clock clock;

    TestFixtures fixtures;

    @BeforeEach
    void setUp() {
        fixtures = new TestFixtures(jdbc, eventService, redis, clock);
    }

    @DisplayName("재고 100개에 1,000명이 동시에 몰려도 초과 판매·중복 예매가 없다")
    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"pessimistic", "optimistic", "conditional", "redisson", "redis-lua"})
    void 재고_100개에_1000명_동시_요청(String strategyName) throws Exception {
        StockDecreaseStrategy strategy = strategies.get(strategyName);
        EventDetail event = fixtures.eventOnSale(STOCK);
        long eventId = event.id();
        long gradeId = event.grades().getFirst().id();
        List<Long> members = fixtures.members(REQUESTS);

        Race.Outcome outcome = Race.run(members.size(), i ->
                reservationService.reserve(eventId, members.get(i), new ReserveRequest(gradeId, 1),
                        UUID.randomUUID().toString(), strategy));

        long[] stats = fixtures.reservationStats(eventId);
        System.out.printf("[동시성] %-12s 성공 %d / 결과 %s / %d ms%n",
                strategyName, outcome.created(), outcome.failures(), outcome.elapsedMillis());

        // 다 팔렸고, 그 이상은 팔리지 않았다
        assertThat(outcome.created()).isEqualTo(STOCK);
        assertThat(outcome.failures()).containsOnlyKeys("SOLD_OUT").containsEntry("SOLD_OUT", REQUESTS - STOCK);
        // 판매 수량 합 = 예매 건수 = 서로 다른 회원 수 = 재고 감소량
        assertThat(stats[0]).isEqualTo(STOCK);
        assertThat(stats[1]).isEqualTo(STOCK);
        assertThat(stats[2]).isEqualTo(STOCK);
        assertThat(fixtures.dbRemaining(gradeId)).isZero();
        // Redis 재고 = DB 재고
        assertThat(fixtures.redisRemaining(gradeId)).isEqualTo(fixtures.dbRemaining(gradeId));
    }

    @DisplayName("같은 회원이 동시에 10번 요청해도 예매는 1건")
    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"pessimistic", "optimistic", "conditional", "redisson", "redis-lua"})
    void 같은_회원_10번_동시_요청(String strategyName) throws Exception {
        StockDecreaseStrategy strategy = strategies.get(strategyName);
        EventDetail event = fixtures.eventOnSale(10);
        long eventId = event.id();
        long gradeId = event.grades().getFirst().id();
        long memberId = fixtures.members(1).getFirst();

        Race.Outcome outcome = Race.run(10, i ->
                reservationService.reserve(eventId, memberId, new ReserveRequest(gradeId, 1),
                        UUID.randomUUID().toString(), strategy));

        long[] stats = fixtures.reservationStats(eventId);
        System.out.printf("[중복]   %-12s 성공 %d / 결과 %s / %d ms%n",
                strategyName, outcome.created(), outcome.failures(), outcome.elapsedMillis());

        assertThat(outcome.created()).isEqualTo(1);
        assertThat(outcome.failures().values().stream().mapToInt(Integer::intValue).sum()).isEqualTo(9);
        if (strategyName.equals("redis-lua")) {
            // Lua는 Redis Set에서 바로 거절하므로, 첫 요청이 커밋 전이면 REQUEST_IN_PROGRESS가 섞인다
            assertThat(outcome.failures().keySet()).isSubsetOf("ALREADY_RESERVED", "REQUEST_IN_PROGRESS");
        } else {
            // DB 전략은 MySQL이 커밋 전 중복 INSERT를 기다리게 하므로 항상 ALREADY_RESERVED
            assertThat(outcome.failures()).containsOnlyKeys("ALREADY_RESERVED");
        }
        assertThat(stats[0]).isEqualTo(1);
        assertThat(fixtures.dbRemaining(gradeId)).isEqualTo(9);
        assertThat(fixtures.redisRemaining(gradeId)).isEqualTo(9);
    }
}
