# ticket-rush

[![CI](https://github.com/yho7177/ticket-rush/actions/workflows/ci.yml/badge.svg?branch=main)](https://github.com/yho7177/ticket-rush/actions/workflows/ci.yml)

**1만 명이 한꺼번에 몰려도 한 장도 더 팔지 않고, 300만 건의 결제를 다음 날 1원까지 맞춰 정산하는 티켓 예매 백엔드입니다.**

선착순 예매 → 결제·환불 → PG 대사 → 기획사 정산으로 이어지는 흐름을 Spring Boot 4 · Java 25 멀티모듈로 구현하고, 결과를 테스트와 부하 측정으로 확인했습니다.

## 핵심 결과

1. **선착순 예매:** 1만 명이 재고 1,000장에 동시에 몰리는 측정 60회에서 초과 판매와 중복 예매가 **0건**이었습니다. 재고 차감 전략 5개를 비교해, 병목이 앱 CPU일 때는 전략 차이가 거의 없고 MySQL로 옮겨간 뒤에야 Redis Lua가 조건부 UPDATE보다 **38%** 빠르다는 것을 확인했습니다.
2. **결제 정합성:** 거절 5% · 응답 타임아웃 3% · 웹훅 중복 10%인 가짜 PG로 10분 동안 부하를 준 뒤, 재고·예매·결제·환불·PG 기록 검증 **14개가 모두 일치**했습니다.
3. **대사와 정산:** 300만 건을 **4분 24초**에 처리합니다. 심어 둔 불일치 3,235건을 **100%** 찾았고, 판매 정산 도중에 강제 종료해도 남은 거래만 이어서 처리해 같은 결과가 나왔습니다.

## 아키텍처

```mermaid
flowchart LR
    user["사용자 · k6"] -->|"예매 · 결제 · 환불"| api["ticketing-api<br/>:8080"]
    api -->|"재고 (Lua) · 멱등 키"| redis[("Redis 7")]
    api -->|"조건부 UPDATE<br/>UNIQUE · CHECK"| mysql[("MySQL 8.4")]
    api -->|"승인 · 조회 · 취소"| pg["mock-pg<br/>:8081"]
    pg -.->|"웹훅 (중복 · 지연)"| api
    pg -->|"날짜별 거래 CSV"| batch["settlement-batch<br/>:8082"]
    batch -->|"대사 · 정산 · 이월"| mysql
    admin["운영자"] -->|"재시작 · 확정 · 지급 표시"| batch
    prom["Prometheus · Grafana"] -.->|"지표 수집"| api
    prom -.-> pg
    prom -.-> batch
```

| 모듈 | 역할 |
|---|---|
| `ticketing-api` | 공연·예매·결제·환불 API, 재고 차감 전략 5개, 만료·결제 복구 스케줄러 |
| `mock-pg` | 지연·타임아웃·중복 웹훅을 일부러 일으키는 가짜 PG. 불일치를 섞은 거래 파일과 정답지도 만든다 |
| `settlement-batch` | 매일 02:00 야간 Job(적재 → 양방향 대사 → 판정 → 정산 → 리포트), 정산 확정·이월 API, 300만 건 데이터 생성 |
| `domain-core` | 상태 enum, 수수료 계산, Flyway 마이그레이션 |

기술: Spring Boot 4.1, Spring Batch, Java 25(가상 스레드), MySQL 8.4, Redis 7(Lua, Redisson), Flyway, Testcontainers, k6, Prometheus, Grafana, GitHub Actions

## 무엇을 왜 이렇게 했나

| 문제 | 선택 | 이유 |
|---|---|---|
| 초과 판매 | 기본값은 DB 조건부 UPDATE 한 문장이고, `CHECK`와 `UNIQUE`가 마지막으로 막는다. 설정을 바꾸면 Redis Lua가 그 앞에서 먼저 거른다 | 외부 시스템 없이 확인과 차감이 한 번에 끝난다. Redis Lua를 써도 덜 팔리는 쪽으로만 어긋난다 ([ADR 0012](docs/decisions/0012-pluggable-stock-strategies.md), [0011](docs/decisions/0011-two-layer-stock-defense.md)) |
| PG 응답이 끊김 | 실패로 단정하지 않고 PG 조회나 웹훅으로 확정한다. PG는 트랜잭션 밖에서 부른다 | PG에서는 승인됐을 수 있다 ([ADR 0015](docs/decisions/0015-payment-flow.md)) |
| 응답과 웹훅이 함께 옴, 결제 버튼 두 번 | 상태를 조건부 UPDATE로 바꾸고 Idempotency-Key를 저장한다 | 먼저 바꾼 쪽만 반영되고 PG는 한 번만 부른다 ([ADR 0017](docs/decisions/0017-idempotency-filter.md)) |
| 그래도 어긋난 거래 | 다음 날 PG 파일과 양방향으로 대사하고, 불일치가 1%를 넘으면 정산 전에 멈춘다 | 틀린 입력으로 돈을 계산하지 않는다 ([ADR 0024](docs/decisions/0024-reconciliation-halt-and-restart.md)) |
| 정산 도중 서버가 죽음 | 거래 번호 구간으로 나눈 파티션마다 마지막 커밋 다음부터 이어 간다 | 끝낸 일을 다시 하지 않고, 빠지거나 겹치는 줄도 없다 ([ADR 0029](docs/decisions/0029-settlement-restart-resume.md)) |
| 환불이 판매보다 많은 날 | 음수 지급액을 그대로 저장하고, 정산을 확정할 때 다음 정산으로 넘긴다 | 배치를 다시 돌려도 이월이 두 번 빠지지 않는다 ([ADR 0033](docs/decisions/0033-carryover-at-confirm.md)) |

나머지 결정은 [설계 결정 기록 33개](docs/decisions/README.md)에 있다.

## 측정 결과

| 항목 | 조건 | 결과 | 근거 |
|---|---|---|---|
| 초과 판매·중복 예매 | 1만 명 × 재고 1,000장, 전략 5개, 60회 | **0건** | [재고](docs/measurements/stock-strategies.md) |
| 예매 처리량, 앱 2코어 | 조건부 UPDATE / Redis Lua, 커넥션 풀 10 | 626 / 624 TPS (앱 CPU가 한도) | [재고](docs/measurements/stock-strategies.md) |
| 예매 처리량, 앱 4코어 | 조건부 UPDATE / Redis Lua, 커넥션 풀 30 | 747 / **1,032 TPS** (MySQL CPU가 한도) | [재고](docs/measurements/stock-strategies.md) |
| 예매 응답 p95, 앱 4코어 | 위와 같음, 1만 명 동시 출발 | 12.4초 / **8.9초** | [재고](docs/measurements/stock-strategies.md) |
| 결제 정합성 | 초당 15건 × 10분, 9,000명 | 검증 **14개 모두 일치** | [결제](docs/measurements/payment-sustained.md) |
| 웹훅 중복 처리 | 웹훅 3,790건 | 103건만 반영, 이미 반영된 3,687건은 무시 | [결제](docs/measurements/payment-sustained.md) |
| 지속 부하 응답 p95 | 위와 같음, PG 지연 50~500ms | 예매 14ms, 결제 507ms | [결제](docs/measurements/payment-sustained.md) |
| 데이터 300만 건 생성 | 버퍼 풀 128 → 512MB, 생성할 때만 FK 검사 끔 | 45분 39초 → **7분 16초 / 6분 7초** (2회) | [생성](docs/measurements/data-generation.md) |
| 대사 정확도 | PG 파일 307만 줄, 심어 둔 불일치 3,235건 | 정답지와 **100% 일치** | [대사](docs/measurements/reconciliation.md) |
| 야간 Job 전체 | 결제 300만 건, 적재부터 리포트까지 | **264.2초** (3회 중앙값, 목표 10분, v1.0 기준) | [정산](docs/measurements/settlement.md) |
| 판매 정산 병렬화 | 단일 스레드 → 파티션 8개 | 81.5초 → **55.8초** (−32%) | [정산](docs/measurements/settlement.md) |
| 정산 금액 검산 | 기획사 990곳, 370,203,053,766원 | 원본에서 다시 계산한 값과 **7개 항목 모두 일치** | [정산](docs/measurements/settlement.md) |
| 강제 종료 후 재시작 | 판매 줄 124만 건을 쓴 시점에 종료 | 남은 1,757,330건만 처리, 결과 체크섬 같음 | [정산](docs/measurements/settlement.md) |
| 정산 확정과 이월 | 기획사 990곳 | **43ms**. 1년치 확정 기록(만든 데이터)이 쌓이면 334ms | [정산](docs/measurements/settlement.md) |

**측정 환경:** AMD Ryzen 7 9800X3D(8코어 16스레드), RAM 32GB, NVMe SSD, Windows 11, Docker Desktop(WSL2).
컨테이너 제한은 ticketing-api CPU 2~4 · 2GB, settlement-batch CPU 1 · 768MB, MySQL CPU 2 · 1GB다. 정산 확정만 앱을 컨테이너 밖에서 실행해 쟀다. 부하 발생기와 서버가 같은 PC에 있으므로 절대값보다 같은 조건에서의 차이를 봐야 한다.

## 실행

Docker가 필요하다. 테스트까지 돌리려면 JDK 25도 있어야 한다.

```bash
docker compose up -d --build   # MySQL, Redis, Prometheus, Grafana, 앱 3개
./gradlew build                # 단위 테스트 + Testcontainers 통합 테스트
```

| 주소 | 용도 |
|---|---|
| http://localhost:8080/actuator/health | ticketing-api |
| http://localhost:8081/actuator/health | mock-pg |
| http://localhost:8082/actuator/health | settlement-batch |
| http://localhost:9090 | Prometheus |
| http://localhost:3000 | Grafana (admin / admin, 대시보드 `ticket-rush JVM`, `ticket-rush 야간 정산`) |

예매부터 환불까지 한 번에 보려면 1분 부하를 돌린다(PowerShell). 끝나면 재고·결제·PG 기록 14개 항목을 자동으로 비교한다. 이미지 빌드와 검증까지 5분쯤 걸리고, 별도 DB(`ticket_load`)를 매번 새로 만들어 쓴다.

```powershell
.\load-test\run-sustained.ps1 -Duration 1m -Stock 300
```

8080이나 8081 포트를 쓸 수 없으면 `-ApiPort 18080 -PgPort 18081`을 붙인다.

- 앱을 IDE에서 실행할 때는 인프라만 띄운다: `docker compose up -d mysql redis prometheus grafana`
- 부하 테스트: [load-test/README.md](load-test/README.md)
- 300만 건 생성·대사·정산: [data-gen/README.md](data-gen/README.md)

## 트러블슈팅

- [1만 명이 몰리자 1,708건이 연결 실패](docs/troubleshooting.md): Tomcat 연결 한도가 원인이었다.
- [커넥션 대기가 1만 건인데 풀을 늘려도 빨라지지 않음](docs/troubleshooting.md): 풀이 아니라 앱 CPU가 한도였다.
- [300만 건 INSERT가 초당 3,200건에서 900건으로 떨어짐](docs/troubleshooting.md): 한 가지씩 바꿔 회원 FK 조회와 보조 인덱스가 버퍼 풀을 두고 다툰 것을 찾았다.
- [대사 결과를 파티션 4개가 동시에 쓰자 데드락](docs/troubleshooting.md): 자동 증가 PK를 자연 키로 바꿨다.

전체 목록은 [트러블슈팅](docs/troubleshooting.md)에 있다.

## 문서

- [설계 결정 기록 (ADR)](docs/decisions/README.md), [PG 거래 파일·정답지 형식](docs/pg-file-format.md)

## 한계

- 실제 PG 연동과 송금은 없다. PG는 `mock-pg`이고, 지급은 상태와 시각만 기록한다.
- PG 웹훅의 서명을 검증하지 않는다. 실제 PG와 연결하려면 먼저 넣어야 한다.
- 부분 환불은 없다. 환불하면 수수료까지 모두 돌려준다.
- 로그인과 관리자 인증이 없다. 회원은 요청에 담긴 번호로 구분한다. 로컬 실행만 전제로 한다.
- `settlement-batch`는 한 대만 띄우는 것을 전제로 한다([ADR 0032](docs/decisions/0032-nightly-scheduler-and-recovery.md)).
