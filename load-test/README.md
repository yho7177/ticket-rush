# 부하 테스트 (k6)

k6는 compose의 `load` 프로필에 컨테이너로 있다. 로컬 설치가 필요 없고, 같은 버전·같은 네트워크로 돈다.

| 파일 | 내용 |
|---|---|
| `lib/config.js` | 공통 설정(기본 URL, 기획사 id, 회원 id 범위)과 공연 등록·결과 집계 함수 |
| `open-run.js` | 판매 시작 몰림: VU `VUS`명(기본 1만)이 재고 `STOCK`장(기본 1,000)에 동시에 1번씩 예매 |
| `double-click.js` | 따닥: 회원마다 같은 Idempotency-Key 3번 + 다른 키 3번을 한꺼번에. 회원당 예매 1건인지 검사 |
| `seed.sql` | 기획사 1개, 회원 1만 명 |
| `verify.sql` | 공연 하나의 판매 수량·예매 건수·초과 판매·중복 회원 검증 |
| `run-strategies.ps1` | 전략 5개 자동 측정, 중앙값 요약 |

## 전체 측정

```powershell
.\load-test\run-strategies.ps1
```

전략마다 같은 순서로 돈다: `ticket_load` DB와 Redis 1번 DB 초기화 → 앱 재시작(`STOCK_STRATEGY` 교체, Flyway가 스키마 생성) → `seed.sql` → 워밍업(2,000 VU) → 측정 3회(회차마다 새 공연) → 따닥 1회.
결과는 `load-test/results/<시각>/`(git 제외)에 회차별 JSON과 `summary.md`로 남는다. 끝나면 앱을 개발 설정(`ticket` DB, Redis 0번, conditional)으로 되돌린다.
개발 데이터(`ticket` DB, Redis 0번)는 건드리지 않는다.

## 하나만 직접

```powershell
$env:STOCK_STRATEGY='redis-lua'; $env:TICKETING_DB_NAME='ticket_load'; $env:TICKETING_REDIS_DB='1'
docker compose up -d --no-deps --force-recreate ticketing-api
docker compose --profile load run --rm --no-deps -e VUS=2000 k6 run -o experimental-prometheus-rw /scripts/open-run.js
```

`SET @event_id = <공연 id>;` 뒤에 `verify.sql`을 붙여 실행하면 판매 결과를 검증한다. Redis 재고는 `docker compose exec redis redis-cli -n 1 GET stock:<등급 id>`.

## 보는 곳

- Grafana `ticket-rush 예매 부하` 대시보드: 결과 코드별 TPS·건수, 서버/k6 p95, 커넥션 풀
- k6는 결과를 Prometheus remote write로 보낸다(`k6_*`, 1초 간격). 앱은 1초 간격으로 수집한다.
