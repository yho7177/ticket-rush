package io.github.yho7177.ticketrush.ticketing.reservation;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.BDDMockito.given;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import org.junit.jupiter.api.Test;
import org.redisson.client.RedisConnectionException;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

/** Redis가 죽었을 때의 응답 매핑만 본다(컨테이너 불필요). */
@WebMvcTest(ReservationController.class)
class ReservationErrorResponseTest {

    @Autowired MockMvc mvc;

    @MockitoBean ReservationService reservationService;
    @MockitoBean ReservationCancelService cancelService;
    // 웹 슬라이스에도 필터(IdempotencyFilter)는 올라온다. Idempotency-Key 없는 요청은 Redis를 건드리지 않는다
    @MockitoBean org.springframework.data.redis.core.StringRedisTemplate redis;

    @Test
    void Spring_Data_Redis_연결_실패는_503() throws Exception {
        given(reservationService.reserve(anyLong(), anyLong(), any(), any()))
                .willThrow(new RedisConnectionFailureException("connection refused"));

        reserve().andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.code").value("STOCK_UNAVAILABLE"));
    }

    @Test
    void Redisson_연결_실패도_503() throws Exception {
        given(reservationService.reserve(anyLong(), anyLong(), any(), any()))
                .willThrow(new RedisConnectionException("connection refused"));

        reserve().andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.code").value("STOCK_UNAVAILABLE"));
    }

    private org.springframework.test.web.servlet.ResultActions reserve() throws Exception {
        return mvc.perform(post("/api/events/1/reservations").header("X-Member-Id", 1)
                .contentType(MediaType.APPLICATION_JSON).content("""
                        {"ticketGradeId": 1, "quantity": 1}"""));
    }
}
