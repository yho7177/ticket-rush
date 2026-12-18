package io.github.yho7177.ticketrush.domain.settlement;

/**
 * 기획사별 일 정산 상태 (settlement.status, ck_settlement_status).
 * 값은 DB CHECK 제약과 같다. 바꾸면 Flyway 마이그레이션도 함께 바꾼다.
 */
public enum SettlementStatus {
    CALCULATED,
    CONFIRMED,
    PAID
}
