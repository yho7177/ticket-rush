package io.github.yho7177.ticketrush.domain.settlement;

/**
 * PG 대사 결과 (reconciliation_result.result_type, ck_reconciliation_result_type).
 * 값은 DB CHECK 제약과 같다. 바꾸면 Flyway 마이그레이션도 함께 바꾼다.
 */
public enum ReconciliationResultType {
    MATCHED,
    MISSING_IN_PG,
    MISSING_IN_OURS,
    AMOUNT_MISMATCH,
    STATUS_MISMATCH
}
