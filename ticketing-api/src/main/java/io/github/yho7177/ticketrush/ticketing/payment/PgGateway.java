package io.github.yho7177.ticketrush.ticketing.payment;

import java.time.LocalDateTime;
import java.util.Optional;

/** PG(mock-pg) 연동. 테스트에서는 가짜 구현으로 바꾼다. */
public interface PgGateway {

    /** 승인 요청. 타임아웃·연결 오류는 예외가 아니라 Unknown으로 돌려준다(실패로 단정하지 않는다). */
    ApproveResult approve(long orderId, long amount);

    /**
     * 주문 번호(reservationId)로 PG 쪽 거래를 조회한다. 없으면 empty.
     *
     * @throws PgUnavailableException PG에 닿지 못했을 때
     */
    Optional<PgTransactionView> find(long orderId);

    /**
     * 전액 취소. PG는 같은 거래의 재취소에 처음 결과를 돌려준다.
     *
     * @throws PgUnavailableException 닿지 못했을 때
     * @throws PgRejectedException    PG가 취소를 거절했을 때(승인 상태가 아님 등)
     */
    CancelResult cancel(String pgTxId);

    sealed interface ApproveResult {
        record Approved(String pgTxId, LocalDateTime approvedAt) implements ApproveResult {}
        record Declined(String reason) implements ApproveResult {}
        /** 같은 주문 번호가 PG에서 처리 중이거나 이미 승인됨 */
        record Duplicate() implements ApproveResult {}
        /** 타임아웃·연결 오류·5xx: 승인됐는지 모른다 */
        record Unknown(String cause) implements ApproveResult {}
    }

    /** @param status PROCESSING | APPROVED | FAILED | CANCELLED */
    record PgTransactionView(long orderId, String pgTxId, long amount, String status, LocalDateTime approvedAt,
                             String cancelTxId, LocalDateTime cancelledAt) {
    }

    record CancelResult(String cancelTxId, LocalDateTime cancelledAt) {
    }

    class PgUnavailableException extends RuntimeException {
        public PgUnavailableException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    class PgRejectedException extends RuntimeException {
        public PgRejectedException(String message) {
            super(message);
        }
    }
}
