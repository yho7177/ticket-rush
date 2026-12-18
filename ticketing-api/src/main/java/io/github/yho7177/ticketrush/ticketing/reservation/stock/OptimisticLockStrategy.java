package io.github.yho7177.ticketrush.ticketing.reservation.stock;

import java.util.concurrent.ThreadLocalRandom;

import io.github.yho7177.ticketrush.ticketing.common.BusinessException;
import io.github.yho7177.ticketrush.ticketing.common.ErrorCode;
import io.github.yho7177.ticketrush.ticketing.config.TicketingProperties;
import io.github.yho7177.ticketrush.ticketing.event.RedisStockRepository;
import io.github.yho7177.ticketrush.ticketing.event.TicketGrade;
import io.github.yho7177.ticketrush.ticketing.event.TicketGradeRepository;
import io.github.yho7177.ticketrush.ticketing.reservation.ReservationDraft;
import io.github.yho7177.ticketrush.ticketing.reservation.ReservationWriter;
import org.springframework.dao.PessimisticLockingFailureException;
import org.springframework.orm.ObjectOptimisticLockingFailureException;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * version 컬럼으로 충돌을 감지하고 재시도한다.
 * 재시도 횟수·간격은 ticketing.stock.optimistic.*. 간격에는 지터를 더해 같은 순간 재충돌을 줄인다.
 */
@Component
class OptimisticLockStrategy extends DbStockStrategySupport {

    private final TicketGradeRepository gradeRepository;
    private final ReservationWriter writer;
    private final TransactionTemplate tx;
    private final TicketingProperties.Optimistic config;

    OptimisticLockStrategy(TicketGradeRepository gradeRepository, ReservationWriter writer, TransactionTemplate tx,
                           RedisStockRepository redisStock, TicketingProperties properties) {
        super(redisStock);
        this.gradeRepository = gradeRepository;
        this.writer = writer;
        this.tx = tx;
        this.config = properties.stock().optimistic();
    }

    @Override
    public String name() {
        return "optimistic";
    }

    @Override
    public long reserve(ReservationDraft draft) {
        for (int attempt = 0; attempt <= config.maxRetries(); attempt++) {
            try {
                Long id = tx.execute(status -> {
                    TicketGrade grade = gradeRepository.findById(draft.ticketGradeId())
                            .orElseThrow(() -> new BusinessException(ErrorCode.TICKET_GRADE_NOT_FOUND));
                    if (!grade.hasStock(draft.quantity())) {
                        throw new BusinessException(ErrorCode.SOLD_OUT);
                    }
                    grade.decrease(draft.quantity());
                    // version 조건 UPDATE를 예매 INSERT보다 먼저 실행한다. INSERT가 먼저면 FK 검사가 등급 행에
                    // 공유 락을 걸고, 이어지는 UPDATE의 배타 락과 엇갈려 데드락이 난다.
                    gradeRepository.saveAndFlush(grade);
                    return writer.insert(draft);
                });
                syncRedisAfterCommit(draft.ticketGradeId(), draft.quantity());
                return id;
            } catch (ObjectOptimisticLockingFailureException | PessimisticLockingFailureException e) {
                // version 충돌, 또는 드물게 데드락 희생자로 선택된 경우 다시 시도한다
                backoff();
            }
        }
        throw new BusinessException(ErrorCode.STOCK_BUSY);
    }

    private void backoff() {
        long base = config.backoff().toMillis();
        long jitter = base == 0 ? 0 : ThreadLocalRandom.current().nextLong(base + 1);
        try {
            Thread.sleep(base + jitter);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new BusinessException(ErrorCode.STOCK_BUSY, e);
        }
    }
}
