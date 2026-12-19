package io.github.yho7177.ticketrush.settlement.reconcile;

import java.time.LocalDate;
import java.time.LocalDateTime;

import io.github.yho7177.ticketrush.domain.payment.PaymentStatus;
import io.github.yho7177.ticketrush.domain.settlement.ReconciliationResultType;

/**
 * 대사 판정 규칙. DB를 모르는 순수 함수라 단위 테스트로 경우를 다 확인한다(ReconcilerTest).
 * <p>
 * 상태는 "대사 날짜 D가 끝난 시점" 기준이다(정답지와 같은 기준, docs/pg-file-format.md 3절).
 * <ul>
 *   <li>PG: D일 파일에 같은 거래의 취소 줄이 있으면 CANCELLED, 없으면 APPROVED</li>
 *   <li>우리: D일 안에 취소(환불)됐으면 CANCELLED. D일 뒤에 환불된 결제는 지금 상태가 CANCELLED여도 D일 끝에는 APPROVED다.
 *       PG는 승인했는데 우리가 READY/FAILED로 남긴 결제(타임아웃 등)는 그 상태 그대로 비교해 STATUS_MISMATCH가 된다</li>
 * </ul>
 * 우선순위: 우리 쪽에 없음 → 금액 다름 → 상태 다름 → 일치. 한 거래에 결과는 하나다.
 */
public final class Reconciler {

    private Reconciler() {
    }

    /**
     * PG 승인 줄 하나와, 같은 거래 번호의 우리 결제(없으면 payment 열이 null).
     */
    public record PgSideRow(String pgTxId, long orderId, long pgAmount, boolean pgCancelled,
                            Long paymentId, Long ourAmount, String ourStatus, LocalDateTime ourCancelledAt) {
    }

    /** D일에 승인된 우리 결제 중 D일 PG 파일에 승인 줄이 없는 것 */
    public record OurSideRow(long paymentId, String pgTxId, long ourAmount, String ourStatus,
                             LocalDateTime ourCancelledAt) {
    }

    public static ReconciliationResult pgSide(PgSideRow row, LocalDate date) {
        String pgStatus = row.pgCancelled() ? PaymentStatus.CANCELLED.name() : PaymentStatus.APPROVED.name();
        if (row.paymentId() == null) {
            return new ReconciliationResult(date, row.pgTxId(), null, ReconciliationResultType.MISSING_IN_OURS,
                    null, row.pgAmount(), null, pgStatus, "우리 결제 없음 (주문 " + row.orderId() + ")");
        }
        String ourStatus = ourStatusAtEndOf(date, row.ourStatus(), row.ourCancelledAt());
        long ourAmount = row.ourAmount();
        ReconciliationResultType type;
        String detail = null;
        if (ourAmount != row.pgAmount()) {
            type = ReconciliationResultType.AMOUNT_MISMATCH;
            long diff = row.pgAmount() - ourAmount;
            detail = "PG 금액이 %,d원 %s".formatted(Math.abs(diff), diff > 0 ? "많음" : "적음");
        } else if (!ourStatus.equals(pgStatus)) {
            type = ReconciliationResultType.STATUS_MISMATCH;
            detail = "우리 " + ourStatus + ", PG " + pgStatus;
        } else {
            type = ReconciliationResultType.MATCHED;
        }
        return new ReconciliationResult(date, row.pgTxId(), row.paymentId(), type, ourAmount, row.pgAmount(),
                ourStatus, pgStatus, detail);
    }

    public static ReconciliationResult ourSide(OurSideRow row, LocalDate date) {
        if (row.pgTxId() == null) {
            // 승인 시각이 있는 결제에 PG 거래 번호가 없으면 데이터가 깨진 것이다. 결과 키가 없으니 조용히 넘기지 않는다
            throw new IllegalStateException("승인된 결제에 pg_tx_id가 없습니다: payment " + row.paymentId());
        }
        return new ReconciliationResult(date, row.pgTxId(), row.paymentId(), ReconciliationResultType.MISSING_IN_PG,
                row.ourAmount(), null, ourStatusAtEndOf(date, row.ourStatus(), row.ourCancelledAt()), null,
                "PG 승인 줄 없음");
    }

    /** D일이 끝난 시점의 우리 결제 상태 */
    static String ourStatusAtEndOf(LocalDate date, String status, LocalDateTime cancelledAt) {
        if (cancelledAt != null && cancelledAt.isBefore(date.plusDays(1).atStartOfDay())) {
            return PaymentStatus.CANCELLED.name();
        }
        if (PaymentStatus.CANCELLED.name().equals(status)) {
            // D일 뒤에 환불됐다: D일 끝에는 승인 상태였다
            return PaymentStatus.APPROVED.name();
        }
        return status;
    }
}
