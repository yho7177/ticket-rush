package io.github.yho7177.ticketrush.ticketing.common;

import org.springframework.http.HttpStatus;

public enum ErrorCode {
    SOLD_OUT(HttpStatus.CONFLICT, "매진되었습니다"),
    ALREADY_RESERVED(HttpStatus.CONFLICT, "이미 이 공연을 예매했습니다"),
    REQUEST_IN_PROGRESS(HttpStatus.CONFLICT, "같은 요청을 처리 중입니다. 같은 Idempotency-Key로 잠시 후 다시 요청해 주세요"),
    IDEMPOTENCY_KEY_CONFLICT(HttpStatus.CONFLICT, "다른 회원이 이미 사용한 Idempotency-Key입니다"),
    NOT_ON_SALE(HttpStatus.BAD_REQUEST, "판매 기간이 아닙니다"),
    INVALID_QUANTITY(HttpStatus.BAD_REQUEST, "예매 수량이 올바르지 않습니다"),
    INVALID_REQUEST(HttpStatus.BAD_REQUEST, "요청 값이 올바르지 않습니다"),
    MISSING_MEMBER_ID(HttpStatus.BAD_REQUEST, "X-Member-Id 헤더가 필요합니다"),
    MEMBER_NOT_FOUND(HttpStatus.NOT_FOUND, "회원을 찾을 수 없습니다"),
    ORGANIZER_NOT_FOUND(HttpStatus.NOT_FOUND, "기획사를 찾을 수 없습니다"),
    EVENT_NOT_FOUND(HttpStatus.NOT_FOUND, "공연을 찾을 수 없습니다"),
    TICKET_GRADE_NOT_FOUND(HttpStatus.NOT_FOUND, "좌석 등급을 찾을 수 없습니다"),
    RESERVATION_NOT_FOUND(HttpStatus.NOT_FOUND, "예매를 찾을 수 없습니다"),
    RESERVATION_EXPIRED(HttpStatus.CONFLICT, "결제 기한이 지난 예매입니다"),
    RESERVATION_NOT_PAYABLE(HttpStatus.CONFLICT, "결제할 수 없는 예매 상태입니다"),
    RESERVATION_NOT_CANCELLABLE(HttpStatus.CONFLICT, "취소할 수 없는 예매 상태입니다. 결제한 예매는 환불을 요청해 주세요"),
    PAYMENT_NOT_FOUND(HttpStatus.NOT_FOUND, "결제를 찾을 수 없습니다"),
    PAYMENT_IN_PROGRESS(HttpStatus.CONFLICT, "결제를 처리 중입니다. 잠시 후 결과를 확인해 주세요"),
    ALREADY_PAID(HttpStatus.CONFLICT, "이미 결제한 예매입니다"),
    PAYMENT_DECLINED(HttpStatus.PAYMENT_REQUIRED, "결제가 거절되었습니다"),
    PAYMENT_CANCELLED_EXPIRED(HttpStatus.CONFLICT, "결제가 승인됐지만 예매가 이미 만료·취소되어 결제를 자동 취소했습니다"),
    PAYMENT_NOT_REFUNDABLE(HttpStatus.CONFLICT, "환불할 수 없는 결제 상태입니다"),
    REFUND_PERIOD_OVER(HttpStatus.CONFLICT, "공연이 시작되어 환불할 수 없습니다"),
    PG_UNAVAILABLE(HttpStatus.SERVICE_UNAVAILABLE, "결제 대행사에 연결할 수 없습니다. 잠시 후 다시 시도해 주세요"),
    STOCK_BUSY(HttpStatus.SERVICE_UNAVAILABLE, "요청이 몰려 처리하지 못했습니다. 잠시 후 다시 시도해 주세요"),
    STOCK_UNAVAILABLE(HttpStatus.SERVICE_UNAVAILABLE, "재고 저장소에 연결할 수 없습니다");

    private final HttpStatus status;
    private final String message;

    ErrorCode(HttpStatus status, String message) {
        this.status = status;
        this.message = message;
    }

    public HttpStatus status() {
        return status;
    }

    public String message() {
        return message;
    }
}
