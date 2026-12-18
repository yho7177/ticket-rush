package io.github.yho7177.ticketrush.ticketing.reservation;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Clock;
import java.util.List;
import java.util.UUID;

import io.github.yho7177.ticketrush.ticketing.IntegrationTestSupport;
import io.github.yho7177.ticketrush.ticketing.TestFixtures;
import io.github.yho7177.ticketrush.ticketing.common.BusinessException;
import io.github.yho7177.ticketrush.ticketing.common.ErrorCode;
import io.github.yho7177.ticketrush.ticketing.event.EventDtos.EventDetail;
import io.github.yho7177.ticketrush.ticketing.event.EventService;
import io.github.yho7177.ticketrush.ticketing.event.RedisStockRepository;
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

class IdempotencyTest extends IntegrationTestSupport {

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

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"pessimistic", "optimistic", "conditional", "redisson", "redis-lua"})
    void 같은_키로_다시_요청하면_처음_결과를_돌려주고_재고는_한_번만_줄어든다(String strategyName) {
        StockDecreaseStrategy strategy = strategies.get(strategyName);
        EventDetail event = fixtures.eventOnSale(10);
        long gradeId = event.grades().getFirst().id();
        List<Long> members = fixtures.members(2);
        String key = UUID.randomUUID().toString();
        ReserveRequest request = new ReserveRequest(gradeId, 2);

        ReservationResult first = reservationService.reserve(event.id(), members.get(0), request, key, strategy);
        ReservationResult second = reservationService.reserve(event.id(), members.get(0), request, key, strategy);

        assertThat(first.replayed()).isFalse();
        assertThat(second.replayed()).isTrue();
        assertThat(second.reservation()).isEqualTo(first.reservation());
        assertThat(fixtures.dbRemaining(gradeId)).isEqualTo(8);
        assertThat(fixtures.redisRemaining(gradeId)).isEqualTo(8);

        // 다른 회원이 같은 키를 쓰면 거절한다
        assertThatThrownBy(() -> reservationService.reserve(event.id(), members.get(1), request, key, strategy))
                .isInstanceOf(BusinessException.class)
                .extracting(e -> ((BusinessException) e).errorCode())
                .isEqualTo(ErrorCode.IDEMPOTENCY_KEY_CONFLICT);
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"pessimistic", "optimistic", "conditional", "redisson", "redis-lua"})
    void 같은_키로_10번_동시에_요청해도_예매는_1건이고_나머지는_처음_결과_또는_처리_중(String strategyName) throws Exception {
        StockDecreaseStrategy strategy = strategies.get(strategyName);
        EventDetail event = fixtures.eventOnSale(10);
        long gradeId = event.grades().getFirst().id();
        long memberId = fixtures.members(1).getFirst();
        String key = UUID.randomUUID().toString();

        Race.Outcome outcome = Race.run(10, i ->
                reservationService.reserve(event.id(), memberId, new ReserveRequest(gradeId, 1), key, strategy));

        System.out.printf("[같은 키] %-12s 생성 %d / 재전달 %d / 결과 %s%n",
                strategyName, outcome.created(), outcome.replayed(), outcome.failures());
        assertThat(outcome.created()).isEqualTo(1);
        assertThat(outcome.replayed() + outcome.failures().getOrDefault("REQUEST_IN_PROGRESS", 0)).isEqualTo(9);
        assertThat(outcome.failures().keySet()).isSubsetOf("REQUEST_IN_PROGRESS");
        if (!strategyName.equals("redis-lua")) {
            // DB 전략은 커밋을 기다렸다가 중복을 보므로 항상 처음 결과를 돌려준다
            assertThat(outcome.failures()).isEmpty();
        }
        assertThat(fixtures.reservationStats(event.id())[0]).isEqualTo(1);
        assertThat(fixtures.dbRemaining(gradeId)).isEqualTo(9);
        assertThat(fixtures.redisRemaining(gradeId)).isEqualTo(9);
    }

    @Test
    void Lua_경로에서_같은_회원의_요청이_처리_중이면_REQUEST_IN_PROGRESS() {
        StockDecreaseStrategy lua = strategies.get("redis-lua");
        EventDetail event = fixtures.eventOnSale(10);
        long gradeId = event.grades().getFirst().id();
        long memberId = fixtures.members(1).getFirst();
        // 앞선 요청이 Lua는 통과했고 DB 커밋 전인 상태: Set에는 회원이 있고 DB에는 예매가 없다
        redis.opsForSet().add(RedisStockRepository.reservedKey(event.id()), Long.toString(memberId));

        assertThatThrownBy(() -> reservationService.reserve(event.id(), memberId, new ReserveRequest(gradeId, 1),
                UUID.randomUUID().toString(), lua))
                .isInstanceOf(BusinessException.class)
                .extracting(e -> ((BusinessException) e).errorCode())
                .isEqualTo(ErrorCode.REQUEST_IN_PROGRESS);
        assertThat(fixtures.redisRemaining(gradeId)).isEqualTo(10);
        assertThat(fixtures.dbRemaining(gradeId)).isEqualTo(10);
    }
}
