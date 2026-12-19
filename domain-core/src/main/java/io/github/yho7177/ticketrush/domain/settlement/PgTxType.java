package io.github.yho7177.ticketrush.domain.settlement;

/**
 * PG 거래 파일의 줄 종류 (pg_transaction.tx_type, ck_pg_transaction_tx_type).
 * 값은 DB CHECK 제약과 같다. 바꾸면 Flyway 마이그레이션도 함께 바꾼다.
 */
public enum PgTxType {
    APPROVE,
    CANCEL
}
