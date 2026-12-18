# 부하 테스트 (k6)

k6는 compose의 `load` 프로필에 컨테이너로 포함되어 있다. 로컬 설치 없이 같은 버전·같은 네트워크에서 실행된다.

| 파일 | 내용 |
|---|---|
| `lib/config.js` | 공통 설정(기본 URL, 기획사 id, 회원 id 범위)과 공연 등록·결과 집계 함수 |
| `open-run.js` | 판매 시작 몰림: VU `VUS`명(기본 1만)이 재고 `STOCK`장(기본 1,000)에 동시에 1번씩 예매 |
| `double-click.js` | 따닥: 회원마다 같은 Idempotency-Key 3번 + 다른 키 3번을 한꺼번에. 회원당 예매 1건인지 검사 |
| `seed.sql` | 기획사 1개, 회원 1만 명 |
| `sustained.js` | 지속 부하: 예매·결제·환불·취소·이탈·재예매를 섞어 일정 속도로 실행 |
| `verify.sql` | 공연 하나의 판매 수량·판매 중 예매·초과 판매·중복 회원 검증 |
| `verify-payments.sql` | 결제·환불 정합성과 PG 거래 비교용 건수 |
| `run-strategies.ps1` | 전략 5개 자동 측정, 중앙값 요약 |
| `run-sustained.ps1` | 지속 부하 실행 후 재고·결제·PG CSV 자동 검증 |

## 재고 전략 비교 (3단계)

```powershell
.\load-test\run-strategies.ps1
```

전략마다 같은 순서로 실행된다: `ticket_load` DB와 Redis 1번 DB 초기화 → 앱 재시작(`STOCK_STRATEGY` 교체, Flyway가 스키마 생성) → `seed.sql` → 워밍업(10,000 VU) → 측정 3회(회차마다 새 공연) → 따닥 1회.
결과는 `load-test/results/<시각>/`(git 제외)에 회차별 JSON과 `summary.md`로 남는다. 끝나면 앱을 개발 설정(`ticket` DB, Redis 0번, conditional)으로 되돌린다.
개발 데이터(`ticket` DB, Redis 0번)는 건드리지 않는다.

## 전략 하나만 직접 실행

```powershell
$env:STOCK_STRATEGY='redis-lua'; $env:TICKETING_DB_NAME='ticket_load'; $env:TICKETING_REDIS_DB='1'
docker compose up -d --no-deps --force-recreate ticketing-api
docker compose --profile load run --rm --no-deps -e VUS=2000 k6 run -o experimental-prometheus-rw /scripts/open-run.js
```

`SET @event_id = <공연 id>;` 뒤에 `verify.sql`(재고·예매)이나 `verify-payments.sql`(결제·환불)을 붙여 실행하면 판매 결과를 검증한다. Redis 재고는 `docker compose exec redis redis-cli -n 1 GET stock:<등급 id>`.

## 결제·환불·만료 지속 부하 (4단계)

```powershell
.\load-test\run-sustained.ps1                                   # 15건/초 × 10분, 재고 3,000, 결제 기한 1분
.\load-test\run-sustained.ps1 -Duration 1m -Stock 300 -SkipBuild # 빠르게 확인
.\load-test\run-sustained.ps1 -ApiPort 18080 -PgPort 18081       # Windows가 8080대를 예약해 막을 때
```

`sustained.js`가 회원마다 예매 뒤 결제 55% · 기한 직전 결제 5% · 결제 뒤 환불 10% · 결제 전 취소 15%(그중 절반은 다시 예매해 결제) · 이탈 15%로 행동한다.
mock-pg는 compose 기본값(지연 50~500ms, 거절 5%, 응답 타임아웃 3%, 웹훅 중복 10%)으로 실행된다.
부하가 끝나면 만료·결제 복구 작업이 모두 처리될 때까지 기다린 뒤 `verify.sql`, `verify-payments.sql`, Redis 재고, 재고 검사 API, mock-pg 거래 CSV(`data/pg-files`)를 비교해 `results/sustained-<시각>/summary.md`에 쓴다.

## 모니터링

- Grafana `ticket-rush 예매 부하` 대시보드: 결과 코드별 TPS·건수, 서버/k6 p95, 커넥션 풀
- k6는 결과를 Prometheus remote write로 보낸다(`k6_*`, 1초 간격). 앱은 1초 간격으로 수집한다.
