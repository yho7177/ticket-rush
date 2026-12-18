package io.github.yho7177.ticketrush.domain.settlement;

/**
 * 정산 상세 행 종류 (settlement_detail.line_type, ck_settlement_detail_line_type).
 * 값은 DB CHECK 제약과 같다. 바꾸면 Flyway 마이그레이션도 함께 바꾼다.
 */
public enum SettlementLineType {
    SALE,
    REFUND,
    ADJUSTMENT
}
