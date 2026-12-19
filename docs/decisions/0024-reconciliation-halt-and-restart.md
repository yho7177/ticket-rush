# 0024. 불일치 1% 초과는 정산 전에 FAILED, 재시작은 처음부터, 실행은 떠 있는 서버 + 명령줄

- **결정:** 대사 뒤 Decider가 `불일치 / 전체 대사 결과 > 1%`(`reconciliation.mismatch-threshold`)면 `HALT`를 내고 Flow가 `.fail()`로 끝난다. Job은 `FAILED`, 종료 코드는 0이 아니고, `settlementStep`은 돌지 않는다. 비교는 나눗셈 없이 `mismatches > 0.01 × total`로 해 정확히 1%는 통과한다.
- **왜 FAILED인가(STOPPED가 아니라):** 1%를 넘는 불일치는 개별 거래가 아니라 파일이 잘렸거나 날짜가 틀린 경우일 가능성이 높고, 그대로 정산하면 지급액이 크게 틀린다. 스케줄러·CI가 별도 규칙 없이 실패로 알아채게 했다.
- **운영자 알림:** ERROR 로그 `[대사 중단] targetDate=… 불일치 n / N건 = x% (기준 1%) 유형별 {…}`, Job ExecutionContext의 판정 근거, 지표 `settlement_reconciliation_halted_total`·`…_mismatch_ratio`·`…_results{type}`. Prometheus 규칙 `ReconciliationHalted`(infra/prometheus/rules)가 halted 증가를 경보로 띄운다.
- **재시작 = 처음부터 다시:** 같은 날짜 = 같은 JobInstance라 고친 PG 파일로 다시 돌리려면 재시작해야 한다. 세 Step을 `allowStartIfComplete(true)`로 두고 Reader의 `saveState(false)`로 이어 읽기를 끈다. 재시작은 보통 PG가 파일을 다시 보낸 뒤라, 지난 파일 기준 위치에서 이어 읽으면 틀린다. 중복은 적재의 `ON DUPLICATE KEY UPDATE`와 결과 upsert가 흡수한다.
- **파티션 이름에 JobExecution id:** Spring Batch는 재시작 때 같은 이름의 파티션에 지난 실행의 컨텍스트(구간·읽은 위치)를 그대로 넣는다(`SimpleStepExecutionSplitter`). 이름을 `e{실행 id}-p{i}`로 바꿔 매번 새 구간으로 나눈다. 소스를 읽다 찾았고, 테스트가 재시작 실행의 파티션 이름을 확인한다.
- **실행 위치:** 떠 있는 settlement-batch 서버의 `POST /api/admin/settlement-jobs?date=`(가상 스레드에서 실행, 202, 실행 중·완료면 409)로 돌리면 지표가 Prometheus에 남는다. `nightly` 프로필로 명령줄 1회 실행도 된다(측정 스크립트가 쓴다). 이때 지표는 프로세스와 함께 사라지고 알림은 로그·종료 코드로만 남는다.
- **대가:** 재시작할 때마다 300만 줄 적재부터 다시 한다(300만 건에서 적재 약 1분, Job 전체 약 2분). 완료된 날짜는 다시 돌릴 수 없어(`JobInstanceAlreadyCompleteException`), 완료 뒤 고쳐야 하면 메타데이터를 지우고 강제로 돌린다. 같은 입력이면 결과가 행 단위로 같다는 것을 300만 건에서 확인했다.
