package io.github.yho7177.ticketrush.ticketing.reservation.stock;

import io.github.yho7177.ticketrush.ticketing.common.BusinessException;
import io.github.yho7177.ticketrush.ticketing.common.ErrorCode;
import io.github.yho7177.ticketrush.ticketing.event.RedisStockRepository;
import io.github.yho7177.ticketrush.ticketing.event.TicketGradeRepository;
import io.github.yho7177.ticketrush.ticketing.reservation.DuplicateReservationException;
import io.github.yho7177.ticketrush.ticketing.reservation.ReservationDraft;
import io.github.yho7177.ticketrush.ticketing.reservation.ReservationWriter;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 2단 방어. ① Redis Lua 한 스크립트로 중복 확인 + 재고 차감 + 회원 Set 추가(대부분의 요청은 여기서 걸러진다)
 * ② DB 조건부 UPDATE + 예매 INSERT(UNIQUE·CHECK가 마지막 방어선).
 * ②가 실패하면 보상 스크립트로 ①을 되돌린다. 보상까지 실패해도 Redis가 DB보다 적게 남을 뿐이라 초과 판매는 없다.
 */
@Component
class RedisLuaStrategy implements StockDecreaseStrategy {

    private static final Logger log = LoggerFactory.getLogger(RedisLuaStrategy.class);

    private final RedisStockRepository redisStock;
    private final TicketGradeRepository gradeRepository;
    private final ReservationWriter writer;
    private final TransactionTemplate tx;

    RedisLuaStrategy(RedisStockRepository redisStock, TicketGradeRepository gradeRepository,
                     ReservationWriter writer, TransactionTemplate tx) {
        this.redisStock = redisStock;
        this.gradeRepository = gradeRepository;
        this.writer = writer;
        this.tx = tx;
    }

    @Override
    public String name() {
        return "redis-lua";
    }

    @Override
    public long reserve(ReservationDraft d) {
        long result = redisStock.tryReserve(d.ticketGradeId(), d.eventId(), d.memberId(), d.quantity());
        if (result == RedisStockRepository.SOLD_OUT) {
            throw new BusinessException(ErrorCode.SOLD_OUT);
        }
        if (result == RedisStockRepository.ALREADY_RESERVED) {
            throw new DuplicateReservationException();
        }
        if (result != RedisStockRepository.OK) {
            throw new BusinessException(ErrorCode.STOCK_UNAVAILABLE);
        }

        try {
            return tx.execute(status -> {
                if (gradeRepository.decreaseIfEnough(d.ticketGradeId(), d.quantity()) == 0) {
                    throw new BusinessException(ErrorCode.SOLD_OUT);
                }
                return writer.insert(d);
            });
        } catch (DuplicateReservationException e) {
            // DB에 이미 예매가 있다 = 회원은 실제로 예매했다. 재고만 돌려주고 Set의 회원은 남긴다.
            compensate(d, false);
            throw e;
        } catch (RuntimeException e) {
            compensate(d, true);
            throw e;
        }
    }

    private void compensate(ReservationDraft d, boolean removeMember) {
        try {
            redisStock.compensate(d.ticketGradeId(), d.eventId(), d.memberId(), d.quantity(), removeMember);
        } catch (RuntimeException e) {
            // Redis 재고가 DB보다 적게 남는다(덜 팔리는 쪽). 운영에서는 대사 배치로 맞춘다.
            log.error("Redis 보상 실패 gradeId={} memberId={} quantity={}", d.ticketGradeId(), d.memberId(),
                    d.quantity(), e);
        }
    }
}
