package io.github.yho7177.ticketrush.ticketing.event;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.stereotype.Repository;

/**
 * Redis에 둔 재고.
 * <ul>
 *   <li>{@code stock:{gradeId}}: 남은 수량. 상세 조회와 Lua 전략이 쓴다.</li>
 *   <li>{@code reserved:event:{eventId}}: 예매한 회원 id Set. Lua 전략의 중복 확인용.</li>
 * </ul>
 */
@Repository
public class RedisStockRepository {

    /** Lua 결과 코드 */
    public static final long OK = 1;
    public static final long SOLD_OUT = -1;
    public static final long ALREADY_RESERVED = -2;
    public static final long STOCK_NOT_LOADED = -3;

    private static final RedisScript<Long> RESERVE =
            RedisScript.of(new ClassPathResource("redis/reserve.lua"), Long.class);
    private static final RedisScript<Long> COMPENSATE =
            RedisScript.of(new ClassPathResource("redis/compensate.lua"), Long.class);

    private final StringRedisTemplate redis;

    public RedisStockRepository(StringRedisTemplate redis) {
        this.redis = redis;
    }

    public static String stockKey(long gradeId) {
        return "stock:" + gradeId;
    }

    public static String reservedKey(long eventId) {
        return "reserved:event:" + eventId;
    }

    public void load(long gradeId, int quantity) {
        redis.opsForValue().set(stockKey(gradeId), Integer.toString(quantity));
    }

    /** gradeId → 남은 수량. Redis에 키가 없으면 결과에서 빠진다. */
    public Map<Long, Integer> remaining(List<Long> gradeIds) {
        Map<Long, Integer> result = new HashMap<>();
        if (gradeIds.isEmpty()) {
            return result;
        }
        List<String> values = redis.opsForValue().multiGet(gradeIds.stream().map(RedisStockRepository::stockKey).toList());
        for (int i = 0; i < gradeIds.size(); i++) {
            String value = values == null ? null : values.get(i);
            if (value != null) {
                result.put(gradeIds.get(i), Integer.parseInt(value));
            }
        }
        return result;
    }

    /** DB 전략이 커밋한 뒤 표시용 재고를 맞춘다. */
    public void decrease(long gradeId, int quantity) {
        redis.opsForValue().decrement(stockKey(gradeId), quantity);
    }

    /** 만료·취소·환불로 DB 재고를 돌려놓은 뒤(커밋 후) Redis도 돌려놓는다. */
    public void increase(long gradeId, int quantity) {
        redis.opsForValue().increment(stockKey(gradeId), quantity);
    }

    /** 키가 없으면 null */
    public Integer get(long gradeId) {
        String value = redis.opsForValue().get(stockKey(gradeId));
        return value == null ? null : Integer.parseInt(value);
    }

    /** 재동기화: 예매한 회원 Set을 DB 기준으로 다시 만든다. */
    public void replaceReservedMembers(long eventId, List<Long> memberIds) {
        redis.delete(reservedKey(eventId));
        if (!memberIds.isEmpty()) {
            redis.opsForSet().add(reservedKey(eventId), memberIds.stream().map(String::valueOf).toArray(String[]::new));
        }
    }

    /** 중복 확인 + 재고 차감 + Set 추가를 한 번에. 결과는 OK / SOLD_OUT / ALREADY_RESERVED / STOCK_NOT_LOADED. */
    public long tryReserve(long gradeId, long eventId, long memberId, int quantity) {
        Long result = redis.execute(RESERVE, List.of(stockKey(gradeId), reservedKey(eventId)),
                Long.toString(memberId), Integer.toString(quantity));
        return result == null ? STOCK_NOT_LOADED : result;
    }

    /**
     * Lua 차감 뒤 DB 단계가 실패했을 때 되돌린다.
     *
     * @param removeMember Set에서 회원도 뺄지. DB가 "이미 예매함"이라고 답했다면 회원은 실제로 예매한 것이므로 남긴다.
     */
    public void compensate(long gradeId, long eventId, long memberId, int quantity, boolean removeMember) {
        redis.execute(COMPENSATE, List.of(stockKey(gradeId), reservedKey(eventId)),
                Long.toString(memberId), Integer.toString(quantity), removeMember ? "1" : "0");
    }
}
