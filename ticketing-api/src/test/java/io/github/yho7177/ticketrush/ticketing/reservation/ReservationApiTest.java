package io.github.yho7177.ticketrush.ticketing.reservation;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.Clock;
import java.time.LocalDateTime;
import java.util.List;

import io.github.yho7177.ticketrush.ticketing.IntegrationTestSupport;
import io.github.yho7177.ticketrush.ticketing.TestFixtures;
import io.github.yho7177.ticketrush.ticketing.event.EventService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import com.jayway.jsonpath.JsonPath;

/** 공연 등록부터 예매까지 HTTP로 확인한다. 재고 전략은 설정값(conditional)을 쓴다. */
@AutoConfigureMockMvc
class ReservationApiTest extends IntegrationTestSupport {

    @Autowired MockMvc mvc;
    @Autowired JdbcTemplate jdbc;
    @Autowired EventService eventService;
    @Autowired StringRedisTemplate redis;
    @Autowired Clock clock;

    TestFixtures fixtures;

    @BeforeEach
    void setUp() {
        fixtures = new TestFixtures(jdbc, eventService, redis, clock);
    }

    @Test
    void 멱등_키가_64자를_넘으면_400이고_64자까지는_받는다() throws Exception {
        var event = fixtures.eventOnSale(10);
        long memberId = fixtures.members(1).getFirst();
        String path = "/api/events/" + event.id() + "/reservations";
        String body = "{\"ticketGradeId\": %d, \"quantity\": 1}".formatted(event.grades().getFirst().id());

        mvc.perform(post(path).header("X-Member-Id", memberId).header("Idempotency-Key", "k".repeat(65))
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_REQUEST"));
        mvc.perform(post(path).header("X-Member-Id", memberId)
                        .header("Idempotency-Key", (java.util.UUID.randomUUID() + "k".repeat(64)).substring(0, 64))
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isCreated());
    }

    @Test
    void 공연_등록부터_예매_멱등_매진까지() throws Exception {
        long organizerId = fixtures.organizer();
        List<Long> members = fixtures.members(3);
        LocalDateTime now = LocalDateTime.now(clock);

        MvcResult created = mvc.perform(post("/api/admin/events").contentType(MediaType.APPLICATION_JSON).content("""
                        {"organizerId": %d, "title": "콘서트", "venue": "체조경기장",
                         "startsAt": "%s", "saleStartsAt": "%s", "saleEndsAt": "%s",
                         "grades": [{"name": "VIP", "price": 198000, "quantity": 3}]}
                        """.formatted(organizerId, now.plusDays(30), now.minusMinutes(5), now.plusHours(1))))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.grades[0].remainingQuantity").value(3))
                .andReturn();
        String body = created.getResponse().getContentAsString();
        long eventId = ((Number) JsonPath.read(body, "$.id")).longValue();
        long gradeId = ((Number) JsonPath.read(body, "$.grades[0].id")).longValue();
        String path = "/api/events/" + eventId + "/reservations";
        String twoTickets = """
                {"ticketGradeId": %d, "quantity": 2}""".formatted(gradeId);

        // 1인 최대 2매
        mvc.perform(post(path).header("X-Member-Id", members.get(0)).contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"ticketGradeId": %d, "quantity": 3}""".formatted(gradeId)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_QUANTITY"));

        // 회원 헤더 없음
        mvc.perform(post(path).contentType(MediaType.APPLICATION_JSON).content(twoTickets))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("MISSING_MEMBER_ID"));

        // 예매 성공: 결제 마감은 10분 뒤
        mvc.perform(post(path).header("X-Member-Id", members.get(0)).header("Idempotency-Key", "key-1")
                        .contentType(MediaType.APPLICATION_JSON).content(twoTickets))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.status").value("PENDING_PAYMENT"))
                .andExpect(jsonPath("$.quantity").value(2));

        // 같은 키 재요청: 200으로 처음 결과
        mvc.perform(post(path).header("X-Member-Id", members.get(0)).header("Idempotency-Key", "key-1")
                        .contentType(MediaType.APPLICATION_JSON).content(twoTickets))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.idempotencyKey").value("key-1"));

        // 같은 회원 다른 키: 이미 예매
        mvc.perform(post(path).header("X-Member-Id", members.get(0)).header("Idempotency-Key", "key-2")
                        .contentType(MediaType.APPLICATION_JSON).content(twoTickets))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("ALREADY_RESERVED"));

        // 남은 1장에 2장 요청: 매진
        mvc.perform(post(path).header("X-Member-Id", members.get(1))
                        .contentType(MediaType.APPLICATION_JSON).content(twoTickets))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("SOLD_OUT"));

        // 상세의 남은 수량은 Redis 값
        mvc.perform(get("/api/events/" + eventId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.grades[0].remainingQuantity").value(1));
    }

    @Test
    void 판매_기간이_아니면_400() throws Exception {
        long memberId = fixtures.members(1).getFirst();
        LocalDateTime now = LocalDateTime.now(clock);
        var event = eventService.create(new io.github.yho7177.ticketrush.ticketing.event.EventDtos.CreateEventRequest(
                fixtures.organizer(), "아직 판매 전", "공연장", now.plusDays(30), now.plusDays(1), now.plusDays(2),
                List.of(new io.github.yho7177.ticketrush.ticketing.event.EventDtos.GradeRequest("R", 10_000, 10))));

        mvc.perform(post("/api/events/" + event.id() + "/reservations").header("X-Member-Id", memberId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"ticketGradeId": %d, "quantity": 1}""".formatted(event.grades().getFirst().id())))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("NOT_ON_SALE"));
    }
}
