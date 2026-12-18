package io.github.yho7177.ticketrush.ticketing.reservation;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Clock;
import java.time.LocalDateTime;
import java.util.UUID;

import io.github.yho7177.ticketrush.ticketing.IntegrationTestSupport;
import io.github.yho7177.ticketrush.ticketing.TestFixtures;
import io.github.yho7177.ticketrush.ticketing.common.BusinessException;
import io.github.yho7177.ticketrush.ticketing.common.ErrorCode;
import io.github.yho7177.ticketrush.ticketing.event.EventDtos.EventDetail;
import io.github.yho7177.ticketrush.ticketing.event.EventService;
import io.github.yho7177.ticketrush.ticketing.event.RedisStockRepository;
import io.github.yho7177.ticketrush.ticketing.reservation.ReservationDtos.ReserveRequest;
import io.github.yho7177.ticketrush.ticketing.reservation.stock.StockDecreaseStrategy;
import io.github.yho7177.ticketrush.ticketing.reservation.stock.StockStrategies;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;

/** Lua로 Redis를 먼저 줄인 뒤 DB 단계가 실패하면 보상 스크립트가 Redis를 되돌린다. */
class RedisLuaCompensationTest extends IntegrationTestSupport {

    @Autowired StockStrategies strategies;
    @Autowired ReservationService reservationService;
    @Autowired JdbcTemplate jdbc;
    @Autowired EventService eventService;
    @Autowired StringRedisTemplate redis;
    @Autowired Clock clock;

    TestFixtures fixtures;
    StockDecreaseStrategy lua;

    @BeforeEach
    void setUp() {
        fixtures = new TestFixtures(jdbc, eventService, redis, clock);
        lua = strategies.get("redis-lua");
    }

    @Test
    void DB가_매진이면_Redis_재고와_회원_Set을_모두_되돌린다() {
        EventDetail event = fixtures.eventOnSale(5);
        long gradeId = event.grades().getFirst().id();
        long memberId = fixtures.members(1).getFirst();
        // Redis에는 5장, DB에는 0장: Lua는 통과하고 DB 조건부 UPDATE가 0행이 된다
        jdbc.update("UPDATE ticket_grade SET remaining_quantity = 0 WHERE id = ?", gradeId);

        assertThatThrownBy(() -> lua.reserve(draft(event.id(), gradeId, memberId)))
                .isInstanceOf(BusinessException.class)
                .extracting(e -> ((BusinessException) e).errorCode()).isEqualTo(ErrorCode.SOLD_OUT);

        assertThat(fixtures.redisRemaining(gradeId)).isEqualTo(5);
        assertThat(isMember(event.id(), memberId)).isFalse();
        assertThat(fixtures.reservationStats(event.id())[0]).isZero();
    }

    @Test
    void DB에_이미_예매가_있으면_재고만_되돌리고_회원은_Set에_남긴다() {
        EventDetail event = fixtures.eventOnSale(5);
        long gradeId = event.grades().getFirst().id();
        long memberId = fixtures.members(1).getFirst();
        reservationService.reserve(event.id(), memberId, new ReserveRequest(gradeId, 1), UUID.randomUUID().toString(), lua);
        // Redis의 회원 Set이 유실된 상황: Lua는 중복을 모르고 통과, DB UNIQUE가 막는다
        redis.delete(RedisStockRepository.reservedKey(event.id()));

        assertThatThrownBy(() -> lua.reserve(draft(event.id(), gradeId, memberId)))
                .isInstanceOf(DuplicateReservationException.class);

        assertThat(fixtures.redisRemaining(gradeId)).isEqualTo(4);
        assertThat(fixtures.dbRemaining(gradeId)).isEqualTo(4);
        assertThat(isMember(event.id(), memberId)).isTrue();
        assertThat(fixtures.reservationStats(event.id())[0]).isEqualTo(1);
    }

    private ReservationDraft draft(long eventId, long gradeId, long memberId) {
        LocalDateTime now = LocalDateTime.now(clock);
        return new ReservationDraft(eventId, gradeId, memberId, 1, UUID.randomUUID().toString(), now, now.plusMinutes(10));
    }

    private boolean isMember(long eventId, long memberId) {
        return Boolean.TRUE.equals(redis.opsForSet().isMember(RedisStockRepository.reservedKey(eventId), Long.toString(memberId)));
    }
}
