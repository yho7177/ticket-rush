-- 대사(6단계, ADR 0023)
-- 1) pg_transaction: PG 파일의 주문 번호·취소 번호를 그대로 담는다. MISSING_IN_OURS 조사와 7단계 환불 정산에 쓴다.
ALTER TABLE pg_transaction
    ADD COLUMN order_id     BIGINT      NOT NULL AFTER pg_tx_id,
    ADD COLUMN cancel_tx_id VARCHAR(64) NULL AFTER tx_type,
    ADD CONSTRAINT ck_pg_transaction_tx_type CHECK (tx_type IN ('APPROVE', 'CANCEL'));

-- 2) reconciliation_result: 거래 하나에 결과 한 행, 키는 (settle_date, pg_tx_id).
--    - 기존 UNIQUE(settle_date, pg_tx_id, result_type)는 다시 대사해 유형이 바뀌면(MISSING_IN_PG → MATCHED)
--      이전 유형 행이 남는다. 키에서 result_type을 뺀다.
--    - AUTO_INCREMENT id를 PK로 두면, 파티션들이 동시에 upsert할 때 중복 행마다 PK 끝(supremum)에
--      X next-key 락이 남아 서로의 INSERT를 기다리는 데드락이 났다(troubleshooting 6단계).
--      자연 키를 클러스터드 PK로 두면 중복은 PK에서 바로 찾고, 파티션마다 자기 키 구간에만 쓴다.
--    - 양쪽 금액·상태를 열로 남겨 관리자 조회와 정답지 검산이 detail 문자열을 파싱하지 않게 한다. 없는 쪽은 NULL.
ALTER TABLE reconciliation_result
    DROP COLUMN id,
    DROP INDEX uk_reconciliation_result,
    ADD PRIMARY KEY (settle_date, pg_tx_id),
    ADD COLUMN our_amount    BIGINT      NULL AFTER result_type,
    ADD COLUMN pg_amount     BIGINT      NULL AFTER our_amount,
    ADD COLUMN our_status    VARCHAR(20) NULL AFTER pg_amount,
    ADD COLUMN pg_status     VARCHAR(20) NULL AFTER our_status,
    ADD COLUMN reconciled_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    -- 판정(유형별 건수)과 관리자 조회(날짜 + 유형)
    ADD INDEX idx_reconciliation_result_date_type (settle_date, result_type);
