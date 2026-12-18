# ticket-rush

선착순 티켓 예매와 일 정산을 다루는 Spring Boot 4 · Java 25 멀티모듈 프로젝트.

## 실행

```bash
docker compose up -d --build   # MySQL, Redis, Prometheus, Grafana, 앱 3개
./gradlew build                # 단위 + Testcontainers 테스트 (Docker 필요)
```

앱을 IntelliJ에서 돌릴 때는 인프라만 띄운다: `docker compose up -d mysql redis prometheus grafana`
(기본 프로필 `local`이 localhost의 MySQL·Redis에 붙는다)

| 주소 | 용도 |
|---|---|
| http://localhost:8080/actuator/health | ticketing-api |
| http://localhost:8081/actuator/health | mock-pg |
| http://localhost:8082/actuator/health | settlement-batch |
| http://localhost:9090 | Prometheus |
| http://localhost:3000 | Grafana (admin / admin, 대시보드 `ticket-rush JVM`) |

## 모듈

| 모듈 | 역할 | 포트 |
|---|---|---|
| `domain-core` | 공통 도메인(상태 enum, 수수료 계산)과 Flyway 마이그레이션 | — |
| `ticketing-api` | 공연·예매·결제·환불 API, 재고 차감 전략 5개, 만료·결제 복구 스케줄러 | 8080 |
| `mock-pg` | 가짜 PG (승인·조회·취소, 지연·타임아웃·중복 웹훅 주입, 날짜별 거래 CSV) | 8081 |
| `settlement-batch` | PG 대사와 기획사 일 정산 배치 (Spring Batch) | 8082 |

## 진행

| 단계 | 내용 | 상태 |
|---|---|---|
| 1 | 뼈대: 멀티모듈, Docker Compose, Flyway 스키마, 수수료 계산, 관측, CI | 완료 |
| 2 | 예매와 동시성: 예매 API, 재고 차감 전략 5개, 동시성·멱등 테스트 | 완료 |
| 3 | 부하 테스트: k6로 전략 5개 비교 ([측정](docs/measurements/stock-strategies.md)) | 완료 |
| 4 | 결제·만료·환불: mock-pg(지연·타임아웃·중복 웹훅), 결제·환불·취소 API, 만료·결제 복구 스케줄러, 경합 테스트, 10분 지속 부하 ([측정](docs/measurements/payment-sustained.md)) | 완료 |
| 5 | 데이터 생성 | 예정 |
| 6 | 대사 | 예정 |
| 7 | 정산 | 예정 |
| 8 | 정리 | 예정 |

### 1단계 완료 기준

- [x] `docker compose up -d --build` 한 번으로 컨테이너 7개 기동
- [x] 앱 3개 `/actuator/health` UP
- [x] Prometheus가 앱 3개 `/actuator/prometheus` 수집, Grafana JVM 대시보드 표시
- [x] `./gradlew build` 통과 (Testcontainers 스키마·제약 테스트 포함)
- [x] GitHub Actions CI 통과 (Testcontainers 포함)

## 문서

- [설계 결정 (ADR)](docs/decisions/README.md)
- [트러블슈팅](docs/troubleshooting.md)
