package io.github.yho7177.ticketrush.ticketing.reservation.stock;

import io.github.yho7177.ticketrush.ticketing.event.RedisStockRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * DB가 재고를 결정하는 전략(비관적·낙관적·조건부·Redisson)의 공통 부분.
 * DB 커밋이 끝난 뒤 Redis 표시용 재고를 줄인다. 여기서 Redis가 실패해도 예매는 이미 확정이므로 로그만 남긴다.
 */
abstract class DbStockStrategySupport implements StockDecreaseStrategy {

    private static final Logger log = LoggerFactory.getLogger(DbStockStrategySupport.class);

    private final RedisStockRepository redisStock;

    DbStockStrategySupport(RedisStockRepository redisStock) {
        this.redisStock = redisStock;
    }

    void syncRedisAfterCommit(long gradeId, int quantity) {
        try {
            redisStock.decrease(gradeId, quantity);
        } catch (RuntimeException e) {
            log.warn("Redis 표시 재고 차감 실패 gradeId={} quantity={}: {}", gradeId, quantity, e.getMessage());
        }
    }
}
