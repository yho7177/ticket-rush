-- 정산(7단계)
-- 1) settlement_detail: 키를 (pg_tx_id, line_type) 클러스터드 PK로 바꾼다(ADR 0030).
--    - AUTO_INCREMENT PK + 보조 UNIQUE는 파티션들이 동시에 다시 upsert할 때 데드락이 난다(6단계 reconciliation_result와 같음).
--    - payment.pg_tx_id가 UNIQUE라 기존 UNIQUE(payment_id, line_type)과 같은 것을 보장한다.
--    6단계까지 이 테이블에 쓰는 코드가 없어 비어 있다.
ALTER TABLE settlement_detail
    DROP COLUMN id,
    DROP INDEX uk_settlement_detail_payment_line,
    ADD COLUMN pg_tx_id VARCHAR(64) NOT NULL AFTER settle_date,
    ADD PRIMARY KEY (pg_tx_id, line_type);

-- 2) batch_skip_log: 데이터 오류로 건너뛴 거래. 같은 날짜를 다시 돌려도 거래당 한 행이다.
--    Job 전체 skip 한도(100건)를 이 테이블의 그날 건수로 센다.
CREATE TABLE batch_skip_log (
    settle_date      DATE         NOT NULL,
    step_name        VARCHAR(100) NOT NULL,
    -- 건너뛴 거래 번호(pg_tx_id)
    item_key         VARCHAR(64)  NOT NULL,
    -- READ, PROCESS, WRITE
    phase            VARCHAR(10)  NOT NULL,
    error_type       VARCHAR(200) NOT NULL,
    message          VARCHAR(500) NULL,
    job_execution_id BIGINT       NOT NULL,
    skipped_at       DATETIME(6)  NOT NULL,
    PRIMARY KEY (settle_date, step_name, item_key),
    CONSTRAINT ck_batch_skip_log_phase CHECK (phase IN ('READ', 'PROCESS', 'WRITE'))
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci;
