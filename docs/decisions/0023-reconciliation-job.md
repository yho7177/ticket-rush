# 0023. 대사 Job: 적재 → PG 기준 대사(파티션) → 우리 기준 대사, 결과는 거래당 한 행 upsert

- **결정:** `nightlySettlementJob`(JobParameter `targetDate` 하나)의 앞부분을 Step 3개로 둔다. 흐름 그림: [nightly-settlement-flow-draft.md](../blog/nightly-settlement-flow-draft.md).
  1. `pgFileLoadStep`: `FlatFileItemReader`로 PG CSV를 읽어 `pg_transaction`에 `INSERT … ON DUPLICATE KEY UPDATE`(청크 5,000, [ADR 0025](0025-reconciliation-chunk-5000.md)).
  2. `pgSideReconcileStep`: PG 승인 줄을 거래 번호 구간 4개로 나눠(파티션) 같은 날 취소 줄·우리 결제를 LEFT JOIN, `MATCHED`·`MISSING_IN_OURS`·`AMOUNT_MISMATCH`·`STATUS_MISMATCH`를 판정한다.
  3. `ourSideReconcileStep`: 그날 승인된 우리 결제 중 PG 승인 줄이 없는 것만 DB가 반조인으로 골라 `MISSING_IN_PG`로 남긴다.
- **판정 규칙은 DB 밖의 순수 함수(`Reconciler`):** 우선순위 "우리 쪽에 없음 → 금액 → 상태 → 일치", 상태는 정답지와 같은 "D일 끝" 기준(우리는 `cancelled_at < D+1`, PG는 같은 파일의 취소 줄). PG는 승인했는데 우리가 `READY`·`FAILED`로 남긴 결제(4단계 타임아웃)도 `STATUS_MISMATCH`로 잡는다. 경우 10개를 단위 테스트로 고정했다.
- **V6 스키마:** `reconciliation_result`의 키를 `(settle_date, pg_tx_id)` 클러스터드 PK로 바꿨다(AUTO_INCREMENT id 삭제). 키에 `result_type`이 있으면 다시 대사해 유형이 바뀔 때(`MISSING_IN_PG` → `MATCHED`) 이전 행이 남고, AUTO_INCREMENT PK는 파티션 동시 upsert에서 데드락을 냈다([트러블슈팅](../troubleshooting.md)). 양쪽 금액·상태를 열로 두고, `pg_transaction`에 `order_id`·`cancel_tx_id`를 더했다.
- **파티션은 id가 아니라 거래 번호 구간:** 파일 순서(승인 시각 순)인 id로 나누면 네 파티션이 결과 PK 전체에 흩어져 쓴다. 거래 번호로 나누고 `ORDER BY pg_tx_id`로 읽으면 파티션마다 PK의 자기 구간에 순서대로 쓰고, 결제 조회(`uk_payment_pg_tx_id`)도 순서대로 읽는다. 경계는 `ORDER BY pg_tx_id LIMIT 1 OFFSET k·N/4`로 UNIQUE 인덱스만 훑어 정한다(300만 건에서 1초 안팎).
- **결과:** 300만 건에서 정답지와 한 건도 다르지 않았다(불일치 3,235건, 유형·금액·상태까지). 측정: [reconciliation.md](../measurements/reconciliation.md).
- **대가·한계:** D일 파일 하나만 본다. D일 뒤 파일에 오는 지난 결제의 취소 줄(늦은 환불)은 `pg_transaction`에 적재만 되고 판정하지 않는다(7단계 환불 정산에서 다룬다). 승인 시각이 자정 경계에서 PG와 하루 어긋난 결제는 D일에 `MISSING_IN_PG`, 다음 날 `MATCHED`로 두 번 나온다. PG가 다시 보낸 파일에서 **빠진** 줄은 지우지 않는다(덮어쓰기만 한다).
