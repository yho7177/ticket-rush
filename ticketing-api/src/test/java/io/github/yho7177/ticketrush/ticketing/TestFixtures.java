package io.github.yho7177.ticketrush.ticketing;

import java.math.BigDecimal;
import java.sql.PreparedStatement;
import java.sql.Statement;
import java.time.Clock;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;

import io.github.yho7177.ticketrush.ticketing.event.EventDtos.CreateEventRequest;
import io.github.yho7177.ticketrush.ticketing.event.EventDtos.EventDetail;
import io.github.yho7177.ticketrush.ticketing.event.EventDtos.GradeRequest;
import io.github.yho7177.ticketrush.ticketing.event.EventService;
import io.github.yho7177.ticketrush.ticketing.event.RedisStockRepository;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;

/** 테스트 데이터 준비와 정합성 조회. */
public final class TestFixtures {

    private static final AtomicLong SEQ = new AtomicLong();

    private final JdbcTemplate jdbc;
    private final EventService eventService;
    private final StringRedisTemplate redis;
    private final Clock clock;

    public TestFixtures(JdbcTemplate jdbc, EventService eventService, StringRedisTemplate redis, Clock clock) {
        this.jdbc = jdbc;
        this.eventService = eventService;
        this.redis = redis;
        this.clock = clock;
    }

    public long organizer() {
        KeyHolder key = new GeneratedKeyHolder();
        jdbc.update(con -> {
            PreparedStatement ps = con.prepareStatement(
                    "INSERT INTO organizer (name, platform_fee_rate, created_at) VALUES (?, ?, NOW(6))",
                    Statement.RETURN_GENERATED_KEYS);
            ps.setString(1, "기획사-" + SEQ.incrementAndGet());
            ps.setBigDecimal(2, new BigDecimal("0.0500"));
            return ps;
        }, key);
        return key.getKey().longValue();
    }

    /** 회원 n명을 한 번에 만들고 id를 돌려준다. */
    public List<Long> members(int n) {
        String batch = UUID.randomUUID().toString().substring(0, 8);
        List<Object[]> rows = new ArrayList<>(n);
        for (int i = 0; i < n; i++) {
            rows.add(new Object[] {"m" + i + "-" + batch + "@test.io", "회원" + i});
        }
        jdbc.batchUpdate("INSERT INTO member (email, name, created_at) VALUES (?, ?, NOW(6))", rows);
        return jdbc.queryForList("SELECT id FROM member WHERE email LIKE ? ORDER BY id", Long.class, "%-" + batch + "@test.io");
    }

    /** 지금 판매 중인 공연과 등급 하나를 만든다(Redis 재고 적재 포함). */
    public EventDetail eventOnSale(int quantity) {
        LocalDateTime now = LocalDateTime.now(clock);
        return eventService.create(new CreateEventRequest(organizer(), "공연-" + SEQ.incrementAndGet(), "공연장",
                now.plusDays(30), now.minusHours(1), now.plusHours(1),
                List.of(new GradeRequest("R", 150_000, quantity))));
    }

    public int dbRemaining(long gradeId) {
        return jdbc.queryForObject("SELECT remaining_quantity FROM ticket_grade WHERE id = ?", Integer.class, gradeId);
    }

    public int redisRemaining(long gradeId) {
        return Integer.parseInt(redis.opsForValue().get(RedisStockRepository.stockKey(gradeId)));
    }

    /** reservation 건수, 수량 합, 서로 다른 회원 수 */
    public long[] reservationStats(long eventId) {
        return jdbc.queryForObject(
                "SELECT COUNT(*), COALESCE(SUM(quantity), 0), COUNT(DISTINCT member_id) FROM reservation WHERE event_id = ?",
                (rs, i) -> new long[] {rs.getLong(1), rs.getLong(2), rs.getLong(3)}, eventId);
    }
}
