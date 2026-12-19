-- 정답지(pg-answer-key-D.csv)를 담을 검산용 테이블. 측정 DB(ticket_gen)와 Job 테스트에서만 쓴다(Flyway 스키마 아님).
-- 적재: data-gen/run-reconciliation.ps1 (LOAD DATA, 빈 금액 → NULL). 검산: data-gen/reconciliation-check.sql
DROP TABLE IF EXISTS answer_key;
CREATE TABLE answer_key (
    result_type VARCHAR(20) NOT NULL,
    pg_tx_id    VARCHAR(64) NOT NULL,
    order_id    BIGINT      NOT NULL,
    our_amount  BIGINT      NULL,
    pg_amount   BIGINT      NULL,
    our_status  VARCHAR(20) NOT NULL,
    pg_status   VARCHAR(20) NOT NULL,
    PRIMARY KEY (pg_tx_id)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci;
