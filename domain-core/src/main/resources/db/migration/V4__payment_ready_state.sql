-- 결제 흐름(4단계): READY로 먼저 저장한 뒤 PG에 승인을 요청한다.
-- READY 시점에는 PG 거래 id가 없으므로 pg_tx_id를 비워 둘 수 있게 한다(UNIQUE는 NULL을 여러 개 허용).
-- created_at은 오래 READY로 남은 결제를 PG 조회로 확정하는 복구 작업이 쓴다.
ALTER TABLE payment
    MODIFY pg_tx_id VARCHAR(64) NULL,
    ADD COLUMN created_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    ADD INDEX idx_payment_status_created (status, created_at);
