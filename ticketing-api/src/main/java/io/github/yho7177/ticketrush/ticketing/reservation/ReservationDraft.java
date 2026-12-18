package io.github.yho7177.ticketrush.ticketing.reservation;

import java.time.LocalDateTime;

/** 검증을 마친 예매 요청. 재고 전략은 이것으로 재고를 줄이고 예매를 저장한다. */
public record ReservationDraft(long eventId, long ticketGradeId, long memberId, int quantity,
                               String idempotencyKey, LocalDateTime createdAt, LocalDateTime expiresAt) {
}
