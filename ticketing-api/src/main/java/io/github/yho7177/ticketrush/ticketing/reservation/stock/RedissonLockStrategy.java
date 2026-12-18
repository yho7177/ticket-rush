package io.github.yho7177.ticketrush.ticketing.reservation.stock;

import java.util.concurrent.TimeUnit;

import io.github.yho7177.ticketrush.ticketing.common.BusinessException;
import io.github.yho7177.ticketrush.ticketing.common.ErrorCode;
import io.github.yho7177.ticketrush.ticketing.config.TicketingProperties;
import io.github.yho7177.ticketrush.ticketing.event.RedisStockRepository;
import io.github.yho7177.ticketrush.ticketing.event.TicketGrade;
import io.github.yho7177.ticketrush.ticketing.event.TicketGradeRepository;
import io.github.yho7177.ticketrush.ticketing.reservation.ReservationDraft;
import io.github.yho7177.ticketrush.ticketing.reservation.ReservationWriter;
import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 등급별 Redisson 분산락을 잡고 DB에서 확인·차감·저장한다.
 * 락은 트랜잭션 바깥에서 잡고, 커밋이 끝난 뒤 푼다(커밋 전에 풀면 다음 요청이 옛 값을 읽는다).
 */
@Component
class RedissonLockStrategy extends DbStockStrategySupport {

    private final RedissonClient redisson;
    private final TicketGradeRepository gradeRepository;
    private final ReservationWriter writer;
    private final TransactionTemplate tx;
    private final TicketingProperties.Redisson config;

    RedissonLockStrategy(RedissonClient redisson, TicketGradeRepository gradeRepository, ReservationWriter writer,
                         TransactionTemplate tx, RedisStockRepository redisStock, TicketingProperties properties) {
        super(redisStock);
        this.redisson = redisson;
        this.gradeRepository = gradeRepository;
        this.writer = writer;
        this.tx = tx;
        this.config = properties.stock().redisson();
    }

    @Override
    public String name() {
        return "redisson";
    }

    @Override
    public long reserve(ReservationDraft draft) {
        RLock lock = redisson.getLock("lock:ticket-grade:" + draft.ticketGradeId());
        boolean locked;
        try {
            locked = lock.tryLock(config.waitTime().toMillis(), config.leaseTime().toMillis(), TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new BusinessException(ErrorCode.STOCK_BUSY, e);
        }
        if (!locked) {
            throw new BusinessException(ErrorCode.STOCK_BUSY);
        }
        try {
            Long id = tx.execute(status -> {
                TicketGrade grade = gradeRepository.findById(draft.ticketGradeId())
                        .orElseThrow(() -> new BusinessException(ErrorCode.TICKET_GRADE_NOT_FOUND));
                if (!grade.hasStock(draft.quantity())) {
                    throw new BusinessException(ErrorCode.SOLD_OUT);
                }
                grade.decrease(draft.quantity());
                return writer.insert(draft);
            });
            syncRedisAfterCommit(draft.ticketGradeId(), draft.quantity());
            return id;
        } finally {
            if (lock.isHeldByCurrentThread()) {
                lock.unlock();
            }
        }
    }
}
