# 0005. 정산 테이블은 payment에 FK를 걸지 않는다

- **결정:** `pg_transaction`, `reconciliation_result`, `settlement_detail`의 `payment_id`(또는 `pg_tx_id`)에는 FK가 없다. 기획사(`organizer`) FK만 둔다.
- **이유:** 대사(reconciliation)는 PG에는 있는데 우리 DB에는 없는 거래(`MISSING_IN_OURS`)를 기록해야 하므로 `payment_id`가 비거나 우리 쪽에 없는 값을 가리킬 수 있다. `ADJUSTMENT` 정산 행도 결제와 무관할 수 있다.
- **대가:** 참조 무결성은 배치 로직과 UNIQUE 키(`settle_date, pg_tx_id, result_type` 등)로 지킨다.
