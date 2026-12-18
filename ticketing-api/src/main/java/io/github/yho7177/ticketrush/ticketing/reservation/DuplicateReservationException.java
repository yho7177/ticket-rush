package io.github.yho7177.ticketrush.ticketing.reservation;

import io.github.yho7177.ticketrush.ticketing.common.BusinessException;
import io.github.yho7177.ticketrush.ticketing.common.ErrorCode;

/**
 * 같은 회원·공연 또는 같은 Idempotency-Key로 이미 예매가 있다.
 * ReservationService가 Idempotency-Key로 다시 찾아 처음 결과를 돌려줄지, ALREADY_RESERVED로 답할지 정한다.
 */
public class DuplicateReservationException extends BusinessException {

    public DuplicateReservationException() {
        super(ErrorCode.ALREADY_RESERVED);
    }

    public DuplicateReservationException(Throwable cause) {
        super(ErrorCode.ALREADY_RESERVED, cause);
    }
}
