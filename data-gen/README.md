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
