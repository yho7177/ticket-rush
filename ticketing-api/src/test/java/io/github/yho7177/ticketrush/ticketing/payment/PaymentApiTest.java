package io.github.yho7177.ticketrush.ticketing.payment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.UUID;

import io.github.yho7177.ticketrush.ticketing.event.RedisStockRepository;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

@AutoConfigureMockMvc
class PaymentApiTest extends PaymentTestSupport {

    @Autowired MockMvc mvc;

    @Test
    void 같은_Idempotency_Key로_결제하면_PG는_한_번만_부르고_처음_응답을_돌려준다() throws Exception {
        Booking b = bookOne();
        String key = UUID.randomUUID().toString();

        MvcResult first = mvc.perform(post("/api/reservations/{id}/payments", b.reservationId())
                        .header("X-Member-Id", b.memberId()).header("Idempotency-Key", key))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("APPROVED"))
                .andExpect(jsonPath("$.reservationStatus").value("CONFIRMED"))
                .andReturn();
        MvcResult second = mvc.perform(post("/api/reservations/{id}/payments", b.reservationId())
                        .header("X-Member-Id", b.memberId()).header("Idempotency-Key", key))
                .andExpect(status().isOk())
                .andExpect(header().string("Idempotent-Replayed", "true"))
                .andReturn();

        assertThat(second.getResponse().getContentAsString()).isEqualTo(first.getResponse().getContentAsString());
        assertThat(pg.approveCalls).hasValue(1);

        // 다른 키면 새 요청: 이미 결제됨
        mvc.perform(post("/api/reservations/{id}/payments", b.reservationId())
                        .header("X-Member-Id", b.memberId()).header("Idempotency-Key", UUID.randomUUID().toString()))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("ALREADY_PAID"));
    }

    @Test
    void 결제_결과를_모르면_202_READY이고_조회_API로_다시_본다() throws Exception {
        Booking b = bookOne();
        pg.mode(FakePgGateway.Mode.TIMEOUT_MISSING);

        mvc.perform(post("/api/reservations/{id}/payments", b.reservationId()).header("X-Member-Id", b.memberId()))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.status").value("READY"));
        mvc.perform(get("/api/reservations/{id}/payment", b.reservationId()).header("X-Member-Id", b.memberId()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("READY"));
    }

    @Test
    void 환불과_취소도_같은_키면_처음_응답() throws Exception {
        Booking paid = bookOne();
        long paymentId = paymentService.pay(paid.reservationId(), paid.memberId()).paymentId();
        String key = UUID.randomUUID().toString();
        for (int i = 0; i < 2; i++) {
            mvc.perform(post("/api/payments/{id}/refunds", paymentId).header("X-Member-Id", paid.memberId())
                            .header("Idempotency-Key", key).contentType(MediaType.APPLICATION_JSON).content("{\"reason\":\"변심\"}"))
                    .andExpect(status().isCreated())
                    .andExpect(jsonPath("$.amount").value(150_000));
        }
        assertThat(pg.cancelCalls).hasValue(1);

        Booking pending = bookOne();
        for (int i = 0; i < 2; i++) {
            mvc.perform(delete("/api/reservations/{id}", pending.reservationId()).header("X-Member-Id", pending.memberId())
                            .header("Idempotency-Key", key))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.status").value("CANCELLED"));
        }
    }

    @Test
    void 웹훅_API는_두_번째에_ALREADY_APPLIED() throws Exception {
        Booking b = bookOne();
        pg.mode(FakePgGateway.Mode.TIMEOUT_MISSING);
        paymentService.pay(b.reservationId(), b.memberId());
        var tx = pg.approveDirectly(b.reservationId(), 150_000);
        String body = """
                {"type":"PAYMENT_APPROVED","orderId":%d,"pgTxId":"%s","amount":150000,"approvedAt":"%s"}
                """.formatted(b.reservationId(), tx.pgTxId(), tx.approvedAt());

        mvc.perform(post("/api/pg/webhooks").contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isOk()).andExpect(jsonPath("$.result").value("CONFIRMED"));
        mvc.perform(post("/api/pg/webhooks").contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isOk()).andExpect(jsonPath("$.result").value("ALREADY_APPLIED"));
    }

    @Test
    void 재고_검사와_재동기화() throws Exception {
        Booking b = bookOne();
        redis.opsForValue().set(RedisStockRepository.stockKey(b.gradeId()), "3"); // Redis가 어긋남

        mvc.perform(get("/api/admin/events/{id}/stock", b.eventId()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].dbRemaining").value(9))
                .andExpect(jsonPath("$[0].redisRemaining").value(3))
                .andExpect(jsonPath("$[0].consistent").value(false));
        mvc.perform(post("/api/admin/events/{id}/stock/resync", b.eventId()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].redisRemaining").value(9))
                .andExpect(jsonPath("$[0].activeReserved").value(1))
                .andExpect(jsonPath("$[0].consistent").value(true));
        assertThat(redis.opsForSet().isMember(RedisStockRepository.reservedKey(b.eventId()), Long.toString(b.memberId())))
                .isTrue();
    }
}
