package io.github.yho7177.ticketrush.ticketing.reservation.stock;

import io.github.yho7177.ticketrush.ticketing.common.BusinessException;
import io.github.yho7177.ticketrush.ticketing.common.ErrorCode;
import io.github.yho7177.ticketrush.ticketing.event.RedisStockRepository;
import io.github.yho7177.ticketrush.ticketing.event.TicketGrade;
import io.github.yho7177.ticketrush.ticketing.event.TicketGradeRepository;
import io.github.yho7177.ticketrush.ticketing.reservation.ReservationDraft;
import io.github.yho7177.ticketrush.ticketing.reservation.ReservationWriter;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

/** SELECT ... FOR UPDATE로 등급 행을 잠그고 확인·차감·저장한다. */
@Component
class PessimisticLockStrategy extends DbStockStrategySupport {

    private final TicketGradeRepository gradeRepository;
    private final ReservationWriter writer;
    private final TransactionTemplate tx;

    PessimisticLockStrategy(TicketGradeRepository gradeRepository, ReservationWriter writer,
                            TransactionTemplate tx, RedisStockRepository redisStock) {
        super(redisStock);
        this.gradeRepository = gradeRepository;
        this.writer = writer;
        this.tx = tx;
    }

    @Override
    public String name() {
        return "pessimistic";
    }

    @Override
    public long reserve(ReservationDraft draft) {
        Long id = tx.execute(status -> {
            TicketGrade grade = gradeRepository.findByIdForUpdate(draft.ticketGradeId())
                    .orElseThrow(() -> new BusinessException(ErrorCode.TICKET_GRADE_NOT_FOUND));
            if (!grade.hasStock(draft.quantity())) {
                throw new BusinessException(ErrorCode.SOLD_OUT);
            }
            grade.decrease(draft.quantity());
            return writer.insert(draft);
        });
        syncRedisAfterCommit(draft.ticketGradeId(), draft.quantity());
        return id;
    }
}
