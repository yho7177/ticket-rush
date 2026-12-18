-- 정산 도메인 테이블 4개 (settlement-batch가 채운다)
-- PG 원장·대사 결과는 우리 쪽에 없는 거래도 담아야 하므로 payment에 FK를 걸지 않는다.
-- 금액은 전부 BIGINT(원 단위)

CREATE TABLE pg_transaction (
    id          BIGINT      NOT NULL AUTO_INCREMENT,
    settle_date DATE        NOT NULL,
    pg_tx_id    VARCHAR(64) NOT NULL,
    tx_type     VARCHAR(20) NOT NULL,
    amount      BIGINT      NOT NULL,
    pg_fee      BIGINT      NOT NULL,
    tx_at       DATETIME(6) NOT NULL,
    PRIMARY KEY (id),
    CONSTRAINT uk_pg_transaction UNIQUE (settle_date, pg_tx_id, tx_type)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci;

CREATE TABLE reconciliation_result (
    id          BIGINT       NOT NULL AUTO_INCREMENT,
    settle_date DATE         NOT NULL,
    pg_tx_id    VARCHAR(64)  NOT NULL,
    -- MISSING_IN_OURS면 비어 있다
    payment_id  BIGINT       NULL,
    result_type VARCHAR(20)  NOT NULL,
    detail      VARCHAR(500) NULL,
    PRIMARY KEY (id),
    CONSTRAINT uk_reconciliation_result UNIQUE (settle_date, pg_tx_id, result_type),
    CONSTRAINT ck_reconciliation_result_type CHECK (result_type IN
        ('MATCHED', 'MISSING_IN_PG', 'MISSING_IN_OURS', 'AMOUNT_MISMATCH', 'STATUS_MISMATCH'))
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci;

CREATE TABLE settlement_detail (
    id           BIGINT      NOT NULL AUTO_INCREMENT,
    settle_date  DATE        NOT NULL,
    organizer_id BIGINT      NOT NULL,
    -- ADJUSTMENT는 결제와 무관할 수 있어 비워 둘 수 있다
    payment_id   BIGINT      NULL,
    line_type    VARCHAR(20) NOT NULL,
    gross_amount BIGINT      NOT NULL,
    platform_fee BIGINT      NOT NULL,
    pg_fee       BIGINT      NOT NULL,
    net_amount   BIGINT      NOT NULL,
    PRIMARY KEY (id),
    CONSTRAINT uk_settlement_detail_payment_line UNIQUE (payment_id, line_type),
    INDEX idx_settlement_detail_date_organizer (settle_date, organizer_id),
    CONSTRAINT fk_settlement_detail_organizer FOREIGN KEY (organizer_id) REFERENCES organizer (id),
    CONSTRAINT ck_settlement_detail_line_type CHECK (line_type IN ('SALE', 'REFUND', 'ADJUSTMENT'))
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci;

CREATE TABLE settlement (
    id            BIGINT      NOT NULL AUTO_INCREMENT,
    settle_date   DATE        NOT NULL,
    organizer_id  BIGINT      NOT NULL,
    total_sales   BIGINT      NOT NULL,
    total_refunds BIGINT      NOT NULL,
    platform_fee  BIGINT      NOT NULL,
    pg_fee        BIGINT      NOT NULL,
    payout_amount BIGINT      NOT NULL,
    status        VARCHAR(20) NOT NULL,
    PRIMARY KEY (id),
    CONSTRAINT uk_settlement_date_organizer UNIQUE (settle_date, organizer_id),
    CONSTRAINT fk_settlement_organizer FOREIGN KEY (organizer_id) REFERENCES organizer (id),
    CONSTRAINT ck_settlement_status CHECK (status IN ('CALCULATED', 'CONFIRMED', 'PAID'))
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci;
