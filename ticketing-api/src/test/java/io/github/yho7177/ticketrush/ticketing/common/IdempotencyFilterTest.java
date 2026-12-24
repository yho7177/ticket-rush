package io.github.yho7177.ticketrush.ticketing.common;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import jakarta.servlet.http.HttpServletResponse;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.HashOperations;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

/** 두 요청의 순서를 정해 두고 봐야 해서 Redis를 mock으로 바꾼다. 실제 Redis 동작은 PaymentApiTest가 본다. */
class IdempotencyFilterTest {

    private static final String BASE = "idem:1:POST:/api/reservations/7/payments:key-1";

    /**
     * 요청 B가 저장된 응답이 없는 것을 본 직후 요청 A가 응답을 저장하고 락을 푼 순서.
     * B는 락을 얻지만 다시 처리하면 안 된다(ALREADY_PAID 409가 A의 성공 응답을 덮는다).
     */
    @Test
    @SuppressWarnings("unchecked")
    void 조회와_락_사이에_앞_요청이_끝났으면_다시_처리하지_않고_그_응답을_돌려준다() throws Exception {
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        HashOperations<String, Object, Object> hash = mock(HashOperations.class);
        ValueOperations<String, String> values = mock(ValueOperations.class);
        when(redis.opsForHash()).thenReturn(hash);
        when(redis.opsForValue()).thenReturn(values);
        when(hash.entries(BASE)).thenReturn(Map.of(), Map.of("status", "200",
                "contentType", "application/json", "body", "{\"status\":\"APPROVED\"}"));
        when(values.setIfAbsent(anyString(), anyString(), any(java.time.Duration.class))).thenReturn(true);

        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/api/reservations/7/payments");
        request.addHeader("X-Member-Id", "1");
        request.addHeader(IdempotencyFilter.HEADER, "key-1");
        MockHttpServletResponse response = new MockHttpServletResponse();
        AtomicInteger processed = new AtomicInteger();

        new IdempotencyFilter(redis).doFilter(request, response, (req, res) -> {
            processed.incrementAndGet();
            ((HttpServletResponse) res).setStatus(409);
        });

        assertThat(processed).hasValue(0);
        assertThat(response.getStatus()).isEqualTo(200);
        assertThat(response.getHeader(IdempotencyFilter.REPLAYED)).isEqualTo("true");
        assertThat(response.getContentAsString(StandardCharsets.UTF_8)).isEqualTo("{\"status\":\"APPROVED\"}");
        verify(hash, never()).putAll(anyString(), anyMap());
        verify(redis).delete(BASE + ":lock");
    }
}
