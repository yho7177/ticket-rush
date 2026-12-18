package io.github.yho7177.ticketrush.ticketing.reservation.stock;

import io.github.yho7177.ticketrush.ticketing.common.BusinessException;
import io.github.yho7177.ticketrush.ticketing.common.ErrorCode;
import io.github.yho7177.ticketrush.ticketing.event.RedisStockRepository;
import io.github.yho7177.ticketrush.ticketing.event.TicketGradeRepository;
import io.github.yho7177.ticketrush.ticketing.reservation.ReservationDraft;
import io.github.yho7177.ticketrush.ticketing.reservation.ReservationWriter;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

/** UPDATE ... SET remaining = remaining - ? WHERE remaining >= ?. 0행이면 매진. 읽기 없이 한 문장으로 끝난다. */
@Component
class ConditionalUpdateStrategy extends DbStockStrategySupport {

    private final TicketGradeRepository gradeRepository;
    private final ReservationWriter writer;
    private final TransactionTemplate tx;

    ConditionalUpdateStrategy(TicketGradeRepository gradeRepository, ReservationWriter writer,
                              TransactionTemplate tx, RedisStockRepository redisStock) {
        super(redisStock);
        this.gradeRepository = gradeRepository;
        this.writer = writer;
        this.tx = tx;
    }

    @Override
    public String name() {
        return "conditional";
    }

    @Override
    public long reserve(ReservationDraft draft) {
        Long id = tx.execute(status -> {
            if (gradeRepository.decreaseIfEnough(draft.ticketGradeId(), draft.quantity()) == 0) {
                throw new BusinessException(ErrorCode.SOLD_OUT);
            }
            return writer.insert(draft);
        });
        syncRedisAfterCommit(draft.ticketGradeId(), draft.quantity());
        return id;
    }
}
