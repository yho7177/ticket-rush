package io.github.yho7177.ticketrush.ticketing.reservation;

import io.github.yho7177.ticketrush.ticketing.common.BusinessException;
import io.github.yho7177.ticketrush.ticketing.common.ErrorCode;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * 예매 INSERT. 재고 전략의 트랜잭션 안에서 불리며, DB 제약 위반을 도메인 예외로 바꾼다.
 * DB 제약이 마지막 방어선이다: UNIQUE(event_id, member_id), UNIQUE(idempotency_key), CHECK(remaining_quantity >= 0).
 */
@Component
public class ReservationWriter {

    private final ReservationRepository repository;

    public ReservationWriter(ReservationRepository repository) {
        this.repository = repository;
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public long insert(ReservationDraft draft) {
        try {
            return repository.saveAndFlush(Reservation.pending(draft)).getId();
        } catch (DataIntegrityViolationException e) {
            throw translate(e);
        }
    }

    static RuntimeException translate(DataIntegrityViolationException e) {
        String message = String.valueOf(e.getMostSpecificCause().getMessage());
        if (message.contains("uk_reservation_event_active_member") || message.contains("uk_reservation_idempotency_key")) {
            return new DuplicateReservationException(e);
        }
        if (message.contains("ck_ticket_grade_remaining")) {
            return new BusinessException(ErrorCode.SOLD_OUT, e);
        }
        return e;
    }
}
