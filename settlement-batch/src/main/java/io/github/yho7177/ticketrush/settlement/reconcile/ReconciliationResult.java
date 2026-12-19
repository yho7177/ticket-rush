package io.github.yho7177.ticketrush.settlement.reconcile;

import java.time.LocalDate;

import io.github.yho7177.ticketrush.domain.settlement.ReconciliationResultType;

/**
 * reconciliation_result 한 행. 없는 쪽의 금액·상태는 null이다(정답지에서는 ABSENT).
 */
public record ReconciliationResult(LocalDate settleDate, String pgTxId, Long paymentId, ReconciliationResultType type,
                                   Long ourAmount, Long pgAmount, String ourStatus, String pgStatus, String detail) {
}
