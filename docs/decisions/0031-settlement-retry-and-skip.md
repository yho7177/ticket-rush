# 0031. 정산 Step의 재시도와 skip: 일시 오류 3번, 데이터 오류는 Job 전체 100건까지

- **결정:** `saleDetailStep`·`refundDetailStep`의 오류를 셋으로 나눈다.

| 오류 | 예 | 처리 |
|---|---|---|
| 일시 오류 (`TransientDataAccessException`) | 데드락, 락 대기 시간 초과 | 200ms부터 2배씩 쉬며 3번 재시도, 그래도 실패하면 Step 실패 |
| 데이터 오류 (`SettlementDataException`, `DataIntegrityViolationException`) | 수수료 합이 결제금액보다 큼, 환불 금액이 판매 금액과 다름 | 그 거래만 건너뛰고 `batch_skip_log`에 기록 |
| 나머지 | 코드 버그, DB 연결 끊김 | 바로 Step 실패. 원인을 고치고 재시작 |

- **한도는 Job 전체 100건:** Spring Batch의 `skipLimit`은 Step(파티션)마다 따로 세어 파티션 8개면 800건까지 넘어간다. 그래서 `batch_skip_log`의 그날 건수로 세는 `SkipPolicy`를 직접 만들었다. 100건까지는 끝까지 가고, 101번째에서 Job이 실패한다. 이미 기록된 거래는 재시작해서 다시 만나도 새로 세지 않는다.
- **기록은 별도 트랜잭션(REQUIRES_NEW):** 쓰기 오류로 건너뛸 때 Spring Batch는 SkipListener를 부른 뒤 그 트랜잭션을 롤백한다. 같은 트랜잭션에 쓰면 기록도 사라진다. 다른 파티션이 방금 남긴 건수를 보려면 커밋도 되어 있어야 한다.
- **경합:** 여러 파티션이 동시에 99건을 보고 함께 넘어가지 않게, 기록과 건수 확인을 한 번에 하나씩 한다(JVM 안의 락). Job은 서버 한 대에서 돈다.
- **대가:** 건너뛰는 순간에는 파티션이 커넥션을 하나 더 쓴다. `grid-size`를 늘리면 커넥션 풀도 `grid-size`보다 크게 늘려야 한다. 날짜를 지우고 처음부터 다시 돌릴 때는([ADR 0029](0029-settlement-restart-resume.md)) 그날 `batch_skip_log`도 함께 지운다.
