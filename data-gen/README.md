# 데이터 생성 (5단계)

정산을 잴 수 있는 하루치 데이터와, 불일치를 일부러 섞은 PG 거래 파일을 같은 시드로 언제든 똑같이 만든다.
결과 기록: [docs/measurements/data-generation.md](../docs/measurements/data-generation.md), 파일 형식: [docs/pg-file-format.md](../docs/pg-file-format.md).

| 파일 | 내용 |
|---|---|
| `run-data-generation.ps1` | 측정 전체 자동화: DB 다시 만들기 → `dataGenerationJob` → Step별 시간·크기·지문 → PG 파일 생성 → (2회차) 비교 |
| `fingerprint.sql` | DB 하나의 테이블별 건수·금액 합계·행 체크섬 |
| `compare.sql` | `ticket_gen`(1회차)과 `ticket_gen_b`(2회차)를 나란히 비교, 모두 `SAME`이면 재현 |

## 실행

```powershell
.\data-gen\run-data-generation.ps1                        # 300만 건, 같은 시드로 두 번 만들어 비교 (mock-pg 포트 18081)
.\data-gen\run-data-generation.ps1 -Count 30000 -Once     # 빠르게 확인
```

결과는 `data-gen/results/<시각>/summary.md`(git 제외)에 남는다. 개발 DB(`ticket`)는 건드리지 않는다.

## 직접 실행

```powershell
# 1) 빈 DB
"DROP DATABASE IF EXISTS ticket_gen; CREATE DATABASE ticket_gen; GRANT ALL PRIVILEGES ON ticket_gen.* TO 'ticket'@'%';" |
  docker compose exec -T -e MYSQL_PWD=root mysql mysql -uroot

# 2) 작업 1회 실행 후 종료. generate 프로필: 작업 연결만 FK 검사 끔(끝에 orphanCheckStep이 고아 행 검사), 웹 서버 없음
docker compose run --rm --no-deps -e DB_NAME=ticket_gen settlement-batch `
  --spring.profiles.active=docker,generate `
  date=2026-11-30 seed=42 count=3000000

# 3) PG 거래 파일·정답지 (data/exports → data/pg-files)
Invoke-RestMethod -Method Post "http://localhost:18081/admin/pg-files?date=2026-11-30&seed=42&overwrite=true"
```

규모(기획사·공연·회원 수, 청크 크기)는 `generation.*` 설정, 불일치 비율은 mock-pg의 `mockpg.generator.*` 설정이다.

## INSERT 속도 원인 가리기

```bash
data-gen/insert-experiment.sh baseline            # Git Bash. 변형: no-unique-checks no-fk-checks no-member-fk fewer-indexes
RUN_TAG=r2 data-gen/insert-experiment.sh no-fk-checks   #       pk-only buffer-512m redo-flush redo-1g tmpfs
awk -f data-gen/analyze.awk data-gen/results/experiments/baseline-500000/samples.tsv   # 5초 구간별 속도·카운터
```

빈 DB(`ticket_exp`)에 스키마를 만들고 변형 하나만 적용한 뒤 작업을 돌린다. MySQL 전역 설정은 끝나면 되돌린다.

# 대사 (6단계)

`nightlySettlementJob`(PG 파일 적재 → 양방향 대사 → 판정)을 300만 건에 돌리고 정답지와 대조한다.
결과 기록: [docs/measurements/reconciliation.md](../docs/measurements/reconciliation.md).

| 파일 | 내용 |
|---|---|
| `run-reconciliation.ps1` | 이미지 빌드 → 대사 결과·PG 적재·야간 Job 메타 비우기 → CLI 실행 → Step 시간·지문 → 정답지 대조 → 같은 날짜 재실행 거절 → 메타 지우고 다시 돌려 지문 비교 |
| `answer-key-table.sql` | 정답지 CSV를 넣을 `answer_key` 테이블 |
| `reconciliation-check.sql` | 정답지와 `reconciliation_result`를 양방향으로 대조, 모두 `SAME`이면 통과 |
| `settlement-check.sql` | 정산 검산(7단계): `settlement_detail`·`settlement`를 원본(결제, 환불, PG 파일)에서 다시 계산한 값과 대조, 모두 `SAME`이면 통과. 먼저 `SET @settle_date = '2026-11-30';` |
| `carryover-check.sql` | 이월 검산(8단계): 확정된 정산 전체에서 음수가 사라지거나 두 번 빠지지 않았는지 확인, 모두 `SAME`이면 통과. 변수 없음 |
| `load-experiment.sh` | `pgFileLoadStep` 속도 원인 가리기(변형: baseline chunk-5000 batch-cpu-2 redo-1g flush-relaxed) |

```powershell
.\data-gen\run-reconciliation.ps1                 # ticket_gen, 2026-11-30. 정답지 대조 + 재실행 멱등성
.\data-gen\run-reconciliation.ps1 -Once -SkipBuild  # 한 번만
.\data-gen\run-reconciliation.ps1 -Once -SkipBuild -ChunkSize 1000  # 청크만 바꿔 비교(ADR 0025)
```

```powershell
# 떠 있는 서버(8082)로 실행·조회
Invoke-RestMethod -Method Post "http://localhost:8082/api/admin/settlement-jobs?date=2026-11-30"
# 강제 종료로 "실행 중"에 묶였으면 먼저 복구한 뒤 위 명령으로 재시작
Invoke-RestMethod -Method Post "http://localhost:8082/api/admin/settlement-jobs/recover?date=2026-11-30"
Invoke-RestMethod "http://localhost:8082/api/admin/reconciliations?date=2026-11-30&type=AMOUNT_MISMATCH&size=20"
# 정산 확정(음수는 다음 정산으로 이월), 지급 표시, 남은 음수 조회
Invoke-RestMethod -Method Post "http://localhost:8082/api/admin/settlements/confirm?date=2026-11-30"
Invoke-RestMethod -Method Post "http://localhost:8082/api/admin/settlements/pay?date=2026-11-30"
Invoke-RestMethod "http://localhost:8082/api/admin/settlements/carryovers"
```
