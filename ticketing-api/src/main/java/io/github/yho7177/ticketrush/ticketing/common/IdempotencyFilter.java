package io.github.yho7177.ticketrush.ticketing.common;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.util.ContentCachingResponseWrapper;

/**
 * 결제·환불·결제 전 취소의 Idempotency-Key. 같은 회원·같은 요청 경로·같은 키면 처음 응답(상태 코드와 본문)을
 * Redis에 24시간 두고 그대로 돌려준다(헤더 Idempotent-Replayed: true).
 * <ul>
 *   <li>첫 요청이 아직 처리 중이면 409 REQUEST_IN_PROGRESS (Redis SET NX 락)</li>
 *   <li>5xx는 저장하지 않는다. 같은 키로 다시 시도할 수 있어야 해서다</li>
 *   <li>키가 없으면 그냥 통과. Redis가 죽어도 그냥 통과(로그만). 결제 중복은 DB 제약이 막는다</li>
 * </ul>
 * 인터셉터가 아니라 필터인 이유: 응답 본문을 감싸서(ContentCachingResponseWrapper) 저장하고 다시 써야 해서다.
 * 예매 생성(POST /api/events/{id}/reservations)은 2단계부터 DB의 idempotency_key로 처리하므로 대상이 아니다.
 */
@Component
public class IdempotencyFilter extends OncePerRequestFilter {

    public static final String HEADER = "Idempotency-Key";
    public static final String REPLAYED = "Idempotent-Replayed";
    static final Duration TTL = Duration.ofHours(24);
    static final Duration LOCK_TTL = Duration.ofSeconds(60);

    private static final Logger log = LoggerFactory.getLogger(IdempotencyFilter.class);
    private static final List<Pattern> TARGETS = List.of(
            Pattern.compile("POST /api/reservations/\\d+/payments"),
            Pattern.compile("POST /api/payments/\\d+/refunds"),
            Pattern.compile("DELETE /api/reservations/\\d+"));

    private final StringRedisTemplate redis;

    public IdempotencyFilter(StringRedisTemplate redis) {
        this.redis = redis;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        String key = request.getHeader(HEADER);
        if (key == null || key.isBlank() || key.length() > 64) {
            return true;
        }
        String target = request.getMethod() + " " + request.getRequestURI();
        return TARGETS.stream().noneMatch(p -> p.matcher(target).matches());
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        String base = "idem:" + request.getHeader("X-Member-Id") + ":" + request.getMethod() + ":"
                + request.getRequestURI() + ":" + request.getHeader(HEADER);
        String lock = base + ":lock";

        Map<Object, Object> saved;
        Boolean locked;
        try {
            saved = redis.opsForHash().entries(base);
            locked = saved.isEmpty() ? redis.opsForValue().setIfAbsent(lock, "1", LOCK_TTL) : null;
            if (Boolean.TRUE.equals(locked)) {
                // 조회와 락 사이에 앞 요청이 응답을 저장하고 락을 풀었을 수 있다. 다시 처리하면 409가 성공 응답을 덮는다
                saved = redis.opsForHash().entries(base);
                if (!saved.isEmpty()) {
                    redis.delete(lock);
                }
            }
        } catch (RuntimeException e) {
            log.warn("Idempotency 저장소(Redis) 사용 불가, 키 없이 처리: {}", e.getMessage());
            chain.doFilter(request, response);
            return;
        }
        if (!saved.isEmpty()) {
            replay(response, saved);
            return;
        }
        if (!Boolean.TRUE.equals(locked)) {
            ErrorResponse body = ErrorResponse.of(ErrorCode.REQUEST_IN_PROGRESS);
            write(response, ErrorCode.REQUEST_IN_PROGRESS.status().value(), MediaType.APPLICATION_JSON_VALUE,
                    "{\"code\":\"" + body.code() + "\",\"message\":\"" + body.message() + "\"}");
            return;
        }

        ContentCachingResponseWrapper wrapper = new ContentCachingResponseWrapper(response);
        try {
            chain.doFilter(request, wrapper);
            int status = wrapper.getStatus();
            if (status < 500) {
                save(base, status, wrapper.getContentType(), new String(wrapper.getContentAsByteArray(), StandardCharsets.UTF_8));
            }
        } finally {
            try {
                redis.delete(lock);
            } catch (RuntimeException e) {
                log.warn("Idempotency 락 해제 실패(60초 뒤 만료): {}", e.getMessage());
            }
            wrapper.copyBodyToResponse();
        }
    }

    private void save(String key, int status, String contentType, String body) {
        try {
            redis.opsForHash().putAll(key, Map.of(
                    "status", Integer.toString(status),
                    "contentType", contentType == null ? "" : contentType,
                    "body", body));
            redis.expire(key, TTL);
        } catch (RuntimeException e) {
            log.warn("Idempotency 응답 저장 실패: {}", e.getMessage());
        }
    }

    private static void replay(HttpServletResponse response, Map<Object, Object> saved) throws IOException {
        response.setHeader(REPLAYED, "true");
        write(response, Integer.parseInt((String) saved.get("status")), (String) saved.get("contentType"),
                (String) saved.get("body"));
    }

    private static void write(HttpServletResponse response, int status, String contentType, String body) throws IOException {
        response.setStatus(status);
        if (contentType != null && !contentType.isEmpty()) {
            response.setContentType(contentType);
        }
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        response.getOutputStream().write(body.getBytes(StandardCharsets.UTF_8));
    }
}
