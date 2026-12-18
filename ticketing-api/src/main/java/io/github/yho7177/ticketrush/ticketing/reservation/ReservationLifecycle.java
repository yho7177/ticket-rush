package io.github.yho7177.ticketrush.ticketing.reservation;

import java.time.Clock;
import java.time.LocalDateTime;

import io.github.yho7177.ticketrush.domain.reservation.ReservationStatus;
import io.github.yho7177.ticketrush.ticketing.common.AfterCommit;
import io.github.yho7177.ticketrush.ticketing.event.RedisStockRepository;
import io.github.yho7177.ticketrush.ticketing.event.TicketGradeRepository;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/**
 * 예매 상태 전이와 재고 반환을 한곳에서 한다.
 * <ul>
 *   <li>PENDING_PAYMENT → CONFIRMED (결제 승인): 재고 그대로</li>
 *   <li>PENDING_PAYMENT → EXPIRED (만료), → CANCELLED (결제 전 취소): 재고 반환</li>
 *   <li>CONFIRMED → CANCELLED (환불): 재고 반환</li>
 * </ul>
 * 전이는 조건부 UPDATE라 동시에 와도 한 번만 성공하고, 재고 반환은 전이에 성공한 쪽만 한다(정확히 한 번).
 * 재고를 돌려놓을 때 Redis 예매 회원 Set에서도 빼서 같은 회원이 다시 예매할 수 있게 한다(ADR 0018).
 * DB 재고는 같은 트랜잭션에서, Redis 재고는 커밋 뒤에 돌려놓는다. Redis가 실패하면 Redis가 DB보다 적게 남는다
 * (덜 팔리는 쪽, ADR 0011). 재동기화 API로 맞춘다.
 */
@Component
public class ReservationLifecycle {

    private static final Logger log = LoggerFactory.getLogger(ReservationLifecycle.class);

    private final ReservationRepository reservations;
    private final TicketGradeRepository grades;
    private final RedisStockRepository redisStock;
    private final MeterRegistry meters;
    private final Clock clock;

    public ReservationLifecycle(ReservationRepository reservations, TicketGradeRepository grades,
                                RedisStockRepository redisStock, MeterRegistry meters, Clock clock) {
        this.reservations = reservations;
        this.grades = grades;
        this.redisStock = redisStock;
        this.meters = meters;
        this.clock = clock;
    }

    /** 결제 기한이 지났으면 EXPIRED로 바꾸고 재고를 돌려놓는다. 이미 다른 상태면 false. */
    @Transactional
    public boolean expire(long reservationId) {
        Reservation r = reservations.findById(reservationId).orElse(null);
        if (r == null || reservations.expireIfDue(reservationId, LocalDateTime.now(clock)) == 0) {
            return false;
        }
        restoreStock(r);
        count(ReservationStatus.EXPIRED);
        return true;
    }

    /** 결제 승인 반영. 예매가 아직 PENDING_PAYMENT일 때만 성공한다. 만료·취소가 먼저였으면 false. */
    @Transactional
    public boolean confirm(long reservationId) {
        boolean confirmed = reservations.transition(reservationId,
                ReservationStatus.PENDING_PAYMENT, ReservationStatus.CONFIRMED) == 1;
        if (confirmed) {
            count(ReservationStatus.CONFIRMED);
        }
        return confirmed;
    }

    /** 결제 전 취소 */
    @Transactional
    public boolean cancelPending(long reservationId) {
        return cancel(reservationId, ReservationStatus.PENDING_PAYMENT);
    }

    /** 환불에 따른 취소 */
    @Transactional
    public boolean cancelConfirmed(long reservationId) {
        return cancel(reservationId, ReservationStatus.CONFIRMED);
    }

    private boolean cancel(long reservationId, ReservationStatus from) {
        Reservation r = reservations.findById(reservationId).orElse(null);
        if (r == null || reservations.transition(reservationId, from, ReservationStatus.CANCELLED) == 0) {
            return false;
        }
        restoreStock(r);
        count(ReservationStatus.CANCELLED);
        return true;
    }

    private void restoreStock(Reservation r) {
        grades.increase(r.getTicketGradeId(), r.getQuantity());
        long gradeId = r.getTicketGradeId();
        long eventId = r.getEventId();
        long memberId = r.getMemberId();
        int quantity = r.getQuantity();
        AfterCommit.run(() -> {
            try {
                // 재고 반환 + 예매 회원 Set에서 제거(다시 예매할 수 있게)를 한 번에
                redisStock.compensate(gradeId, eventId, memberId, quantity, true);
            } catch (RuntimeException e) {
                log.warn("Redis 재고 반환 실패 gradeId={} memberId={} quantity={} (재동기화 필요): {}",
                        gradeId, memberId, quantity, e.getMessage());
            }
        });
    }

    private void count(ReservationStatus to) {
        meters.counter("ticketing.reservation.transitions", "to", to.name()).increment();
    }
}
