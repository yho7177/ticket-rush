# 0016. V4 마이그레이션: payment.pg_tx_id NULL 허용, created_at 추가

- **결정:** `payment.pg_tx_id`를 NULL 허용으로 바꾸고(UNIQUE는 유지, MySQL은 NULL 여러 개를 허용), `created_at`과 `(status, created_at)` 인덱스를 추가한다.
- **이유:** 결제를 PG 호출 전에 `READY`로 먼저 저장하므로 그때는 PG 거래 번호가 없다. 결제 복구 작업은 "오래된 READY"를 `(status, created_at)`으로 찾는다.
- **거절 뒤 재시도는 같은 행을 쓴다:** `uk_payment_reservation`(예매당 결제 1건)은 그대로 두고, `FAILED` 결제를 조건부 UPDATE로 `READY`로 되돌린다. 결제 이력 테이블은 두지 않았다.
- **V1을 고치지 않은 이유:** 1단계 스키마는 결제가 PG 승인 뒤에 생긴다고 가정했다. 이미 적용한 마이그레이션은 고치지 않는다는 원칙대로 새 파일을 추가했다.
