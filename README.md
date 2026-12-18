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
| `ticketing-api` | 예매·결제 API (JPA, Redis) | 8080 |
| `mock-pg` | 가짜 PG (결제 승인·취소, 정산 원장) | 8081 |
| `settlement-batch` | PG 대사와 기획사 일 정산 배치 (Spring Batch) | 8082 |

## 진행

| 단계 | 내용 | 상태 |
|---|---|---|
| 1 | 뼈대: 멀티모듈, Docker Compose, Flyway 스키마, 수수료 계산, 관측, CI | 완료 |
| 2 | 예매와 동시성 | 예정 |
| 3 | _TODO_ | 예정 |
| 4 | _TODO_ | 예정 |
| 5 | _TODO_ | 예정 |
| 6 | _TODO_ | 예정 |
| 7 | _TODO_ | 예정 |
| 8 | _TODO_ | 예정 |

### 1단계 완료 기준

- [x] `docker compose up -d --build` 한 번으로 컨테이너 7개 기동
- [x] 앱 3개 `/actuator/health` UP
- [x] Prometheus가 앱 3개 `/actuator/prometheus` 수집, Grafana JVM 대시보드 표시
- [x] `./gradlew build` 통과 (Testcontainers 스키마·제약 테스트 포함)
- [ ] GitHub Actions CI 통과 (첫 push 후 확인)

## 문서

- [설계 결정 (ADR)](docs/decisions/README.md)
- [트러블슈팅](docs/troubleshooting.md)
