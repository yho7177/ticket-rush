# ticket-rush

선착순 티켓 예매부터 결제·환불, 다음 날 대사·정산까지 이어지는 흐름을 Spring Boot 4 · Java 25 멀티모듈로 구현한 프로젝트입니다.
"판매 시작 순간 1만 명이 몰려도 한 장도 더 팔지 않는다", "결제 응답이 끊기거나 웹훅이 두 번 와도 돈과 좌석이 어긋나지 않는다"를 목표로 하고, 모든 주장을 테스트와 부하 측정으로 확인합니다.

## 핵심 결과

| 주제 | 결과 | 근거 |
|---|---|---|
| 재고 차감 전략 5개 비교 | 1만 명 × 재고 1,000장, 전략·조건별 30회 측정에서 초과 판매·중복 예매 0건. 앱 2코어에서는 전략 차이가 거의 없고(앱 CPU가 상한), 앱 4코어에서 병목이 MySQL로 옮겨가자 Redis Lua가 1,032 TPS로 조건부 UPDATE(747)보다 38% 빨랐다 | [측정](docs/measurements/stock-strategies.md), [ADR 0011](docs/decisions/0011-two-layer-stock-defense.md) |
| 결제·환불·만료 정합성 | 거절 5%·응답 타임아웃 3%·웹훅 중복 10%인 가짜 PG를 상대로 10분 지속 부하(9,000명). DB 재고·Redis 재고·예매·결제·환불·PG 거래 파일 검증 14개 모두 일치 | [측정](docs/measurements/payment-sustained.md), [ADR 0015](docs/decisions/0015-payment-flow.md) |
| 중복 요청 | 응답과 웹훅이 함께 와도 조건부 UPDATE로 한 번만 반영(웹훅 3,687건 무시), 같은 Idempotency-Key 동시 요청은 PG를 한 번만 호출 | [ADR 0017](docs/decisions/0017-idempotency-filter.md) |
| 정산용 데이터 300만 건 | 하루치(회원 100만, 예매·결제 300만, 환불 3%)와 불일치를 섞은 PG 거래 파일을 Spring Batch로 생성. 같은 시드 2회 결과가 행 체크섬·파일 해시까지 같다. 45분 걸리던 생성을 한 가지씩 바꿔 원인(회원 FK 조회 + 보조 인덱스가 128MB 버퍼 풀을 두고 다툼)을 가려 7분 안팎으로 줄였다 | [측정](docs/measurements/data-generation.md), [ADR 0022](docs/decisions/0022-buffer-pool-and-generation-fk.md) |
| 대사 300만 건 | PG 파일 307만 줄을 적재해 양방향 대사. 심어 둔 불일치 3,235건(금액 1,491 · PG에 없음 885 · 우리에 없음 565 · 상태 294)을 정답지와 100% 같게 찾았다. Job 약 2분(청크 5,000, 로드맵의 1,000보다 적재 24% 빠름을 번갈아 7회 측정으로 확인하고 바꿈), 같은 날짜는 재실행 거절, 메타를 지우고 다시 돌려도 결과 300만 행 체크섬이 같다. 불일치가 1%를 넘으면 정산 전에 FAILED로 멈추고 알림 | [측정](docs/measurements/reconciliation.md), [ADR 0023](docs/decisions/0023-reconciliation-job.md), [ADR 0024](docs/decisions/0024-reconciliation-halt-and-restart.md), [ADR 0025](docs/decisions/0025-reconciliation-chunk-5000.md) |
| 정산 300만 건 | 적재부터 리포트까지 야간 Job 전체 264.2초(3회 중앙값, 목표 10분). 기획사 990곳, 지급액 370,203,053,766원, 검산 7개 항목 모두 일치. 판매 Step은 파티션 8개로 단일 스레드보다 32% 짧다(81.5 → 55.8초). 판매 줄 124만 건에서 강제 종료한 뒤 복구·재시작하니 나머지 1,757,330건만 이어서 처리했고, 상세 줄 체크섬이 중단 없이 돌린 결과와 같다 | [측정](docs/measurements/settlement.md), [ADR 0029](docs/decisions/0029-settlement-restart-resume.md), [ADR 0030](docs/decisions/0030-settlement-detail-key.md) |

## 설계 요약

- **재고:** Redis Lua로 중복 확인·차감을 먼저 하고, DB 조건부 UPDATE와 `UNIQUE`·`CHECK` 제약이 마지막 방어선이다. 둘이 어긋나면 덜 팔리는 쪽으로만 어긋나게 했다.
- **결제:** READY 저장 → 트랜잭션 밖에서 PG 호출 → 조건부 UPDATE로 반영. 타임아웃은 실패로 단정하지 않고 PG 조회로 확정한다. 승인과 만료가 겹치면 상태를 먼저 바꾼 쪽이 이기고, 진 승인은 자동 취소한다.
- **재고 반환:** 만료·취소·환불은 상태 전이에 성공한 쪽만 DB·Redis 재고를 돌려놓아 정확히 한 번 반환된다.
- **마지막 안전망:** 그래도 어긋난 건은 다음 날 PG 거래 파일과 양방향으로 대사해 찾고, 불일치가 1%를 넘으면 정산 전에 멈춘다([흐름 그림](docs/blog/nightly-settlement-flow-draft.md)).

## 모듈

| 모듈 | 역할 | 포트 |
|---|---|---|
| `domain-core` | 공통 도메인(상태 enum, 수수료 계산)과 Flyway 마이그레이션 | — |
| `ticketing-api` | 공연·예매·결제·환불 API, 재고 차감 전략 5개, 만료·결제 복구 스케줄러 | 8080 |
| `mock-pg` | 가짜 PG (승인·조회·취소, 지연·타임아웃·중복 웹훅 주입, 날짜별 거래 CSV, 불일치를 섞은 PG 파일·정답지 생성) | 8081 |
| `settlement-batch` | 데이터 생성(`dataGenerationJob`), 야간 정산(`nightlySettlementJob`: PG 파일 적재·양방향 대사·판정·정산·리포트), 매일 02:00 스케줄러, 대사·정산 관리자 API (Spring Batch) | 8082 |

기술: Spring Boot 4.1, Java 25(가상 스레드), MySQL 8.4, Redis 7(Lua, Redisson), Flyway, Testcontainers, k6, Prometheus, Grafana, GitHub Actions.

## 실행

```bash
docker compose up -d --build   # MySQL, Redis, Prometheus, Grafana, 앱 3개
./gradlew build                # 단위 + Testcontainers 테스트 (Docker 필요)
```

IntelliJ에서 앱을 실행할 때는 인프라만 띄운다: `docker compose up -d mysql redis prometheus grafana`
(기본 프로필 `local`이 localhost의 MySQL·Redis에 연결한다)

| 주소 | 용도 |
|---|---|
| http://localhost:8080/actuator/health | ticketing-api |
| http://localhost:8081/actuator/health | mock-pg |
| http://localhost:8082/actuator/health | settlement-batch |
| http://localhost:9090 | Prometheus |
| http://localhost:3000 | Grafana (admin / admin, 대시보드 `ticket-rush JVM`, `ticket-rush 야간 정산`) |

부하 테스트 실행 방법은 [load-test/README.md](load-test/README.md)에 있다. 데이터 생성과 대사 측정은 [data-gen/README.md](data-gen/README.md).

## 진행

| 단계 | 내용 | 상태 |
|---|---|---|
| 1 | 기반: 멀티모듈, Docker Compose, Flyway 스키마, 수수료 계산, 관측, CI | 완료 |
| 2 | 예매와 동시성: 예매 API, 재고 차감 전략 5개, 동시성·멱등 테스트 | 완료 |
| 3 | 부하 테스트: k6로 전략 5개 비교 ([측정](docs/measurements/stock-strategies.md)) | 완료 |
| 4 | 결제·만료·환불: mock-pg(지연·타임아웃·중복 웹훅), 결제·환불·취소 API, 만료·결제 복구 스케줄러, 경합 테스트, 10분 지속 부하 ([측정](docs/measurements/payment-sustained.md)) | 완료 |
| 5 | 데이터 생성: `dataGenerationJob` 300만 건, PG 거래 파일·정답지 생성기, 같은 시드 재현성 검사, INSERT 병목 원인 가리기 ([측정](docs/measurements/data-generation.md)) | 완료 |
| 6 | 대사: `nightlySettlementJob` 앞단(PG 파일 적재, 양방향 대사, 1% 초과 시 중단), 대사 조회 API, 정답지 대조, 재실행 멱등성, 청크 1,000→5,000 ([측정](docs/measurements/reconciliation.md)) | 완료 |
| 7 | 정산: `nightlySettlementJob` 뒷단(판매·환불 상세, 기획사별 일 합계, 리포트), 파티션 8개와 이어 하기 재시작, 재시도·skip 기록, 야간 스케줄러와 복구 API, 검산 SQL ([측정](docs/measurements/settlement.md)) | 완료 |
| 8 | 정리 | 예정 |

### 1단계 완료 기준

- [x] `docker compose up -d --build` 한 번으로 컨테이너 7개 기동
- [x] 앱 3개 `/actuator/health` UP
- [x] Prometheus가 앱 3개 `/actuator/prometheus` 수집, Grafana JVM 대시보드 표시
- [x] `./gradlew build` 통과 (Testcontainers 스키마·제약 테스트 포함)
- [x] GitHub Actions CI 통과 (Testcontainers 포함)

## 문서

- [설계 결정 기록 (ADR)](docs/decisions/README.md): 무엇을 왜 그렇게 정했는지
- [트러블슈팅](docs/troubleshooting.md): 실제로 막혔던 문제와 원인·해결
- 측정: [재고 차감 전략 5개](docs/measurements/stock-strategies.md), [결제·환불·만료 지속 부하](docs/measurements/payment-sustained.md), [데이터 생성 300만 건](docs/measurements/data-generation.md), [대사 300만 건](docs/measurements/reconciliation.md), [정산 300만 건](docs/measurements/settlement.md)
- [PG 거래 파일·정답지 형식](docs/pg-file-format.md)
- 글: [선착순 재고 차감 전략 5가지 비교](docs/blog/stock-strategies-draft.md), [야간 정산 Job 흐름(초안)](docs/blog/nightly-settlement-flow-draft.md), [300만 건 정산 배치, 파티셔닝과 재시작](docs/blog/settlement-partition-restart-draft.md)
