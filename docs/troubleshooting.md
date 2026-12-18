# 트러블슈팅

막혔던 문제를 문제 / 원인 / 해결 순으로 짧게 남긴다.

## Java 25 toolchain에는 Gradle 9.1 이상이 필요 (1일차)
- **문제/원인:** Gradle은 버전마다 실행·컴파일할 수 있는 Java 버전이 정해져 있고, Java 25는 9.1부터 지원한다.
- **해결:** Wrapper를 9.9.4(작성 시점 최신)로 두고 `toolchain { languageVersion = 25 }`로 고정했다.

## DB 없이 빌드 테스트 통과시키기 (1일차)
- **문제:** DB가 없는 날에도 `@SpringBootTest`가 DataSource 생성에서 실패하면 안 된다.
- **해결:** ticketing-api는 테스트 전용 설정에서 JDBC·JPA 자동 구성을 끄고, DB가 필요한 테스트는 `@Testcontainers(disabledWithoutDocker = true)`로 Docker가 있을 때만 실제 MySQL로 돌린다.

## Windows에서 마운트한 my.cnf를 MySQL이 무시함 (2일차)
- **문제:** compose로 띄운 MySQL이 healthy인데 `@@global.time_zone`이 `SYSTEM`(UTC)으로 남았다. charset이 utf8mb4로 보인 건 8.4 기본값이었을 뿐이다.
- **원인:** Windows 바인드 마운트 파일은 컨테이너 안에서 777로 보인다. MySQL은 누구나 쓸 수 있는 설정 파일을 `World-writable config file ... is ignored` 경고와 함께 건너뛴다.
- **해결:** `infra/mysql/conf.d`를 `/etc/mysql/conf-src`에 읽기 전용으로 마운트하고, entrypoint에서 `conf.d`로 복사해 644로 바꾼 뒤 원래 entrypoint를 실행한다.
- **교훈:** healthy는 "떠 있다"일 뿐 설정이 먹었다는 뜻이 아니다. 설정값은 쿼리로 직접 확인한다.

## settlement-batch의 /actuator/health가 응답하지 않음 (3일차)
- **문제:** 8082 포트로 health를 부를 수 없고 앱이 뜨자마자 종료됐다.
- **원인:** 의존성에 웹 서버가 없었다. actuator만으로는 HTTP 포트가 열리지 않고, 할 일이 없는 배치 앱은 바로 끝난다.
- **해결:** `spring-boot-starter-webmvc`를 추가해 health·prometheus 엔드포인트를 연다.

## ticketing-api가 MySQL에 붙지 못함 (3일차)
- **문제/원인:** data-jpa만 있고 `mysql-connector-j`가 빠져 있어 JDBC 드라이버를 찾지 못했다.
- **해결:** `runtimeOnly(libs.mysql.connector.j)` 추가.

## 두 앱이 동시에 Flyway를 실행해 버전을 나눠 적용 (4일차)
- **현상:** compose에서 두 앱이 같은 순간 떠서 settlement-batch가 V1·V3, ticketing-api가 V2를 적용했다.
- **원인:** Flyway는 DB 잠금으로 마이그레이션을 하나씩 직렬화한다. 그래서 결과는 정확하지만(각 버전 한 번씩) 누가 무엇을 적용할지는 정해지지 않는다.
- **판단:** 지금은 안전하다. 로그를 읽기 쉽게 하려면 한 앱만 Flyway를 켜고 다른 앱은 `spring.flyway.enabled=false`로 둔다.

## 상태 enum과 DB CHECK 값이 어긋날 위험 (5일차)
- **문제:** 상태값이 Java enum과 Flyway SQL의 CHECK 두 곳에 있어, 한쪽만 바꾸면 런타임에 INSERT가 실패한다.
- **해결:** `StatusEnumSchemaTest`가 마이그레이션 SQL의 CHECK 값을 읽어 enum과 순서까지 비교한다. Docker 없이 도는 단위 테스트라 빌드마다 잡힌다.

## 1 CPU로 제한한 컨테이너에서 JVM이 Serial GC를 고름 (6일차)
- **발견:** Prometheus 지표의 `jvm_gc_pause_seconds{gc="Copy"}`·`MarkSweepCompact`를 보고 앱 3개가 모두 Serial GC로 돈다는 걸 알았다.
- **원인:** JVM은 CPU 2개 미만이거나 메모리 1792MB 미만이면 "서버급 머신"이 아니라고 보고 G1 대신 Serial GC를 쓴다. `cpus: 1.0`, `mem_limit: 768m`이 여기에 걸린다.
- **판단:** 성능 측정 전에 GC를 명시적으로 고정해야 결과를 해석할 수 있다(예: `-XX:+UseG1GC`). 측정 단계에서 결정하고 ADR로 남긴다.

## Windows에서 커밋한 gradlew가 CI에서 Permission denied (6일차, 예방)
- **원인:** Windows 파일 시스템에는 실행 권한이 없어, 그대로 커밋하면 `gradlew`가 644로 올라간다.
- **해결:** CI에 `chmod +x gradlew` 단계를 넣었고, 첫 커밋 때 `git update-index --chmod=+x gradlew`로 저장소에도 실행 권한을 기록한다.
