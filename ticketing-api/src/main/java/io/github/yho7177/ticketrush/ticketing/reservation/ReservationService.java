package io.github.yho7177.ticketrush.ticketing.reservation;

import java.time.Clock;
import java.time.LocalDateTime;
import java.util.Optional;
import java.util.UUID;

import io.github.yho7177.ticketrush.ticketing.common.BusinessException;
import io.github.yho7177.ticketrush.ticketing.common.ErrorCode;
import io.github.yho7177.ticketrush.ticketing.config.TicketingProperties;
import io.github.yho7177.ticketrush.ticketing.event.Event;
import io.github.yho7177.ticketrush.ticketing.event.EventRepository;
import io.github.yho7177.ticketrush.ticketing.event.TicketGrade;
import io.github.yho7177.ticketrush.ticketing.event.TicketGradeRepository;
import io.github.yho7177.ticketrush.ticketing.member.MemberRepository;
import io.github.yho7177.ticketrush.ticketing.reservation.ReservationDtos.ReservationResponse;
import io.github.yho7177.ticketrush.ticketing.reservation.ReservationDtos.ReservationResult;
import io.github.yho7177.ticketrush.ticketing.reservation.ReservationDtos.ReserveRequest;
import io.github.yho7177.ticketrush.ticketing.reservation.stock.StockDecreaseStrategy;
import io.github.yho7177.ticketrush.ticketing.reservation.stock.StockStrategies;
import org.springframework.stereotype.Service;

/**
 * 선착순 예매. 검증 → Idempotency-Key 확인 → 재고 전략 호출.
 * 트랜잭션은 재고 전략이 잡는다(락 범위를 전략마다 다르게 가져가야 하므로).
 */
@Service
public class ReservationService {

    /** reservation.idempotency_key VARCHAR(64) */
    private static final int MAX_KEY_LENGTH = 64;

    private final EventRepository eventRepository;
    private final TicketGradeRepository gradeRepository;
    private final MemberRepository memberRepository;
    private final ReservationRepository reservationRepository;
    private final StockStrategies strategies;
    private final TicketingProperties.Reservation config;
    private final Clock clock;
    private final ReservationMetrics metrics;

    public ReservationService(EventRepository eventRepository, TicketGradeRepository gradeRepository,
                              MemberRepository memberRepository, ReservationRepository reservationRepository,
                              StockStrategies strategies, TicketingProperties properties, Clock clock,
                              ReservationMetrics metrics) {
        this.eventRepository = eventRepository;
        this.gradeRepository = gradeRepository;
        this.memberRepository = memberRepository;
        this.reservationRepository = reservationRepository;
        this.strategies = strategies;
        this.config = properties.reservation();
        this.clock = clock;
        this.metrics = metrics;
    }

    /** 설정된 전략(ticketing.stock.strategy)으로 예매하고, 결과를 지표로 남긴다. */
    public ReservationResult reserve(long eventId, long memberId, ReserveRequest request, String idempotencyKey) {
        StockDecreaseStrategy strategy = strategies.configured();
        try {
            ReservationResult result = reserve(eventId, memberId, request, idempotencyKey, strategy);
            metrics.record(strategy.name(), result.replayed() ? "REPLAYED" : "CREATED");
            return result;
        } catch (BusinessException e) {
            metrics.record(strategy.name(), e.errorCode().name());
            throw e;
        } catch (RuntimeException e) {
            metrics.record(strategy.name(), "ERROR");
            throw e;
        }
    }

    /** 전략을 직접 고른다. 같은 테스트로 다섯 전략을 검증할 때 쓴다. */
    ReservationResult reserve(long eventId, long memberId, ReserveRequest request, String idempotencyKey,
                              StockDecreaseStrategy strategy) {
        String key = (idempotencyKey == null || idempotencyKey.isBlank()) ? UUID.randomUUID().toString() : idempotencyKey;
        if (key.length() > MAX_KEY_LENGTH) {
            throw new BusinessException(ErrorCode.INVALID_REQUEST);
        }

        Optional<Reservation> previous = reservationRepository.findByIdempotencyKey(key);
        if (previous.isPresent()) {
            return replay(previous.get(), memberId);
        }

        int quantity = request.quantity();
        if (quantity < 1 || quantity > config.maxQuantityPerMember()) {
            throw new BusinessException(ErrorCode.INVALID_QUANTITY);
        }
        Event event = eventRepository.findById(eventId)
                .orElseThrow(() -> new BusinessException(ErrorCode.EVENT_NOT_FOUND));
        TicketGrade grade = gradeRepository.findById(request.ticketGradeId())
                .filter(g -> g.getEventId().equals(eventId))
                .orElseThrow(() -> new BusinessException(ErrorCode.TICKET_GRADE_NOT_FOUND));
        LocalDateTime now = LocalDateTime.now(clock);
        if (!event.isOnSale(now)) {
            throw new BusinessException(ErrorCode.NOT_ON_SALE);
        }
        if (!memberRepository.existsById(memberId)) {
            throw new BusinessException(ErrorCode.MEMBER_NOT_FOUND);
        }
        // 판매 중인 예매가 있는 회원은 재고를 건드리기 전에 답한다(같은 키면 처음 결과). 만료·취소된 예매만 있으면 다시 예매할 수 있다. 전략마다 "매진"과 "이미 예매" 중 무엇이 먼저
        // 나오는지 달라지지 않게 하고, 재시도하는 회원이 락을 잡지 않게 한다. 동시 요청은 UNIQUE가 막는다.
        if (reservationRepository.existsActive(eventId, memberId)) {
            return resolveDuplicate(eventId, memberId, key);
        }

        ReservationDraft draft = new ReservationDraft(eventId, grade.getId(), memberId, quantity, key, now,
                now.plus(config.paymentTimeout()));
        try {
            long id = strategy.reserve(draft);
            Reservation saved = reservationRepository.findById(id).orElseThrow();
            return new ReservationResult(ReservationResponse.from(saved), false);
        } catch (DuplicateReservationException e) {
            return resolveDuplicate(eventId, memberId, key);
        }
    }

    /**
     * 중복이 감지됐을 때 응답을 정한다.
     * <ol>
     *   <li>같은 Idempotency-Key의 예매가 커밋돼 있으면 그 결과(200)</li>
     *   <li>이 회원의 판매 중인 다른 예매가 커밋돼 있으면 ALREADY_RESERVED</li>
     *   <li>둘 다 없으면 같은 회원의 요청이 아직 처리 중(커밋 전)이다 → REQUEST_IN_PROGRESS.
     *       Redis Lua 전략에서 같은 키가 동시에 오면 여기로 온다. DB 전략은 MySQL이 커밋 전 중복 INSERT를
     *       기다리게 하므로 1·2번으로 끝난다.</li>
     * </ol>
     */
    private ReservationResult resolveDuplicate(long eventId, long memberId, String key) {
        Optional<Reservation> sameKey = reservationRepository.findByIdempotencyKey(key);
        if (sameKey.isPresent()) {
            return replay(sameKey.get(), memberId);
        }
        if (reservationRepository.existsActive(eventId, memberId)) {
            // 그 사이 같은 키의 요청이 커밋됐을 수 있어 한 번 더 본다
            return reservationRepository.findByIdempotencyKey(key)
                    .map(r -> replay(r, memberId))
                    .orElseThrow(() -> new BusinessException(ErrorCode.ALREADY_RESERVED));
        }
        throw new BusinessException(ErrorCode.REQUEST_IN_PROGRESS);
    }

    private static ReservationResult replay(Reservation previous, long memberId) {
        if (previous.getMemberId() != memberId) {
            throw new BusinessException(ErrorCode.IDEMPOTENCY_KEY_CONFLICT);
        }
        return new ReservationResult(ReservationResponse.from(previous), true);
    }
}
