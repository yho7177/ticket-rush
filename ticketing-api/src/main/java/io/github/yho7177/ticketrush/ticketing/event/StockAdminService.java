package io.github.yho7177.ticketrush.ticketing.event;

import java.time.Clock;
import java.time.LocalDateTime;
import java.util.List;

import io.github.yho7177.ticketrush.domain.reservation.ReservationStatus;
import io.github.yho7177.ticketrush.ticketing.common.BusinessException;
import io.github.yho7177.ticketrush.ticketing.common.ErrorCode;
import io.github.yho7177.ticketrush.ticketing.reservation.Reservation;
import io.github.yho7177.ticketrush.ticketing.reservation.ReservationRepository;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

/**
 * 재고 검사와 재동기화. DB가 정답이다(ADR 0011).
 * <ul>
 *   <li>검사: 등급마다 DB 남은 수량 = Redis 남은 수량, 총 수량 − DB 남은 수량 = 판매 중인 예매 수량 합(결제 대기 + 확정)</li>
 *   <li>재동기화: Redis 재고와 예매 회원 Set을 DB 기준으로 다시 싣는다. 판매 중에 돌리면 처리 중인 Lua 차감과 겹칠 수 있어
 *       판매가 끝났거나 조용할 때 쓴다.</li>
 *   <li>판매가 끝난 지 하루 안 된 공연은 5분마다 검사하고, 어긋나면 경고 로그와 지표를 남긴다.</li>
 * </ul>
 */
@Service
public class StockAdminService {

    private static final Logger log = LoggerFactory.getLogger(StockAdminService.class);

    /** @param consistent dbRemaining = redisRemaining 이고 total − dbRemaining = activeReserved */
    public record GradeStock(long gradeId, int total, int dbRemaining, Integer redisRemaining, long activeReserved,
                             boolean consistent) {
    }

    private final EventRepository events;
    private final TicketGradeRepository grades;
    private final ReservationRepository reservations;
    private final RedisStockRepository redisStock;
    private final MeterRegistry meters;
    private final Clock clock;

    public StockAdminService(EventRepository events, TicketGradeRepository grades, ReservationRepository reservations,
                             RedisStockRepository redisStock, MeterRegistry meters, Clock clock) {
        this.events = events;
        this.grades = grades;
        this.reservations = reservations;
        this.redisStock = redisStock;
        this.meters = meters;
        this.clock = clock;
    }

    public List<GradeStock> check(long eventId) {
        requireEvent(eventId);
        return grades.findByEventIdOrderByIdAsc(eventId).stream().map(g -> {
            Integer redis = redisStock.get(g.getId());
            long active = reservations.activeQuantity(g.getId());
            boolean ok = redis != null && redis == g.getRemainingQuantity()
                    && g.getTotalQuantity() - g.getRemainingQuantity() == active;
            return new GradeStock(g.getId(), g.getTotalQuantity(), g.getRemainingQuantity(), redis, active, ok);
        }).toList();
    }

    /** DB 기준으로 Redis를 다시 싣고 결과(재동기화 뒤 검사)를 돌려준다. */
    public List<GradeStock> resync(long eventId) {
        requireEvent(eventId);
        for (TicketGrade g : grades.findByEventIdOrderByIdAsc(eventId)) {
            Integer before = redisStock.get(g.getId());
            redisStock.load(g.getId(), g.getRemainingQuantity());
            if (before == null || before != g.getRemainingQuantity()) {
                log.warn("재고 재동기화 gradeId={} redis {} → {}", g.getId(), before, g.getRemainingQuantity());
            }
        }
        // 회원 Set = 판매 중(결제 대기·확정) 예매의 회원. 만료·취소한 회원은 다시 예매할 수 있으므로 넣지 않는다
        redisStock.replaceReservedMembers(eventId, reservations.findByEventId(eventId).stream()
                .filter(r -> r.getStatus() == ReservationStatus.PENDING_PAYMENT || r.getStatus() == ReservationStatus.CONFIRMED)
                .map(Reservation::getMemberId).toList());
        return check(eventId);
    }

    @Scheduled(fixedDelayString = "${ticketing.scheduling.stock-check-interval}",
            initialDelayString = "${ticketing.scheduling.stock-check-interval}")
    public void checkEndedEvents() {
        LocalDateTime now = LocalDateTime.now(clock);
        for (Event e : events.findBySaleEndsAtBetween(now.minusDays(1), now)) {
            for (GradeStock s : check(e.getId())) {
                if (!s.consistent()) {
                    log.warn("판매 종료 공연 재고 불일치 eventId={} {}", e.getId(), s);
                    meters.counter("ticketing.stock.mismatch").increment();
                }
            }
        }
    }

    private void requireEvent(long eventId) {
        if (!events.existsById(eventId)) {
            throw new BusinessException(ErrorCode.EVENT_NOT_FOUND);
        }
    }
}
