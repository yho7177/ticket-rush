# 트러블슈팅

개발 중 실제로 막혔던 문제를 문제 · 원인 · 해결 순으로 기록한다. 괄호 안은 해당 단계다.

## Java 25 toolchain에는 Gradle 9.1 이상이 필요 (1단계)
- **원인:** Gradle은 버전마다 실행·컴파일할 수 있는 Java 버전이 정해져 있고, Java 25는 9.1부터 지원한다.
- **해결:** Wrapper를 9.9.4(작성 시점 최신)로 두고 `toolchain { languageVersion = 25 }`로 고정했다.

## DB 없는 환경에서도 빌드 테스트가 통과해야 함 (1단계)
- **문제:** DB가 없는 환경에서도 `@SpringBootTest`가 DataSource 생성 단계에서 실패하면 안 된다.
- **해결:** ticketing-api는 테스트 전용 설정에서 JDBC·JPA 자동 구성을 끄고, DB가 필요한 테스트는 `@Testcontainers(disabledWithoutDocker = true)`로 Docker가 있을 때만 실제 MySQL로 돌린다.

## Windows에서 마운트한 my.cnf를 MySQL이 무시함 (1단계)
- **문제:** compose로 띄운 MySQL이 healthy인데 `@@global.time_zone`이 `SYSTEM`(UTC)으로 남았다. charset이 utf8mb4로 보인 건 8.4 기본값이었을 뿐이다.
- **원인:** Windows 바인드 마운트 파일은 컨테이너 안에서 777로 보인다. MySQL은 누구나 쓸 수 있는 설정 파일을 `World-writable config file ... is ignored` 경고와 함께 건너뛴다.
- **해결:** `infra/mysql/conf.d`를 `/etc/mysql/conf-src`에 읽기 전용으로 마운트하고, entrypoint에서 `conf.d`로 복사해 644로 바꾼 뒤 원래 entrypoint를 실행한다.
- **교훈:** healthy는 "떠 있다"일 뿐 설정이 먹었다는 뜻이 아니다. 설정값은 쿼리로 직접 확인한다.

## settlement-batch의 /actuator/health가 응답하지 않음 (1단계)
- **문제:** 8082 포트로 health를 부를 수 없고 앱이 뜨자마자 종료됐다.
- **원인:** 의존성에 웹 서버가 없었다. actuator만으로는 HTTP 포트가 열리지 않고, 할 일이 없는 배치 앱은 바로 끝난다.
- **해결:** `spring-boot-starter-webmvc`를 추가해 health·prometheus 엔드포인트를 열었다.

## ticketing-api가 MySQL에 붙지 못함 (1단계)
- **원인:** data-jpa만 있고 `mysql-connector-j`가 빠져 있어 JDBC 드라이버를 찾지 못했다.
- **해결:** `runtimeOnly(libs.mysql.connector.j)`를 추가했다.

## 두 앱이 동시에 Flyway를 실행해 버전을 나눠 적용 (1단계)
- **문제:** compose에서 두 앱이 같은 순간 떠서 settlement-batch가 V1·V3, ticketing-api가 V2를 적용했다.
- **원인:** Flyway는 DB 잠금으로 마이그레이션을 하나씩 직렬화한다. 그래서 결과는 정확하지만(각 버전 한 번씩) 누가 무엇을 적용할지는 정해지지 않는다.
- **판단:** 결과는 안전하다. 로그를 읽기 쉽게 하려면 한 앱만 Flyway를 켜고 다른 앱은 `spring.flyway.enabled=false`로 둔다.

## 상태 enum과 DB CHECK 값이 어긋날 위험 (1단계)
- **문제:** 상태값이 Java enum과 Flyway SQL의 CHECK 두 곳에 있어, 한쪽만 바꾸면 런타임에 INSERT가 실패한다.
- **해결:** `StatusEnumSchemaTest`가 마이그레이션 SQL의 CHECK 값을 읽어 enum과 순서까지 비교한다. Docker 없이 도는 단위 테스트라 빌드마다 잡힌다.

## 1 CPU로 제한한 컨테이너에서 JVM이 Serial GC를 고름 (1단계)
- **문제:** Prometheus 지표의 `jvm_gc_pause_seconds{gc="Copy"}`·`MarkSweepCompact`를 보고 앱 3개가 모두 Serial GC로 돈다는 걸 알았다.
- **원인:** JVM은 CPU 2개 미만이거나 메모리 1792MB 미만이면 "서버급 머신"이 아니라고 보고 G1 대신 Serial GC를 쓴다. `cpus: 1.0`, `mem_limit: 768m`이 여기에 걸린다.
- **해결:** 성능 측정 전에 GC를 명시적으로 고정해야 결과를 해석할 수 있다. 3단계에서 모든 앱에 `-XX:+UseG1GC`를 지정했다([ADR 0014](decisions/0014-load-test-environment.md)).

## Windows에서 커밋한 gradlew가 CI에서 Permission denied (1단계, 예방)
- **원인:** Windows 파일 시스템에는 실행 권한이 없어, 그대로 커밋하면 `gradlew`가 644로 올라간다.
- **해결:** CI에 `chmod +x gradlew` 단계를 넣었고, 첫 커밋 때 `git update-index --chmod=+x gradlew`로 저장소에도 실행 권한을 기록한다.

## 낙관적 락 전략에서 데드락 위험 (2단계)
- **원인:** Hibernate는 IDENTITY 엔티티를 `save()` 즉시 INSERT하고, 변경 감지 UPDATE는 flush 때 한다. 예매 INSERT의 FK 검사가 등급 행에 **공유 락**을 걸고, 이어지는 재고 UPDATE가 **배타 락**을 요구하면 두 트랜잭션이 서로를 기다린다.
- **해결:** 재고 UPDATE를 `saveAndFlush`로 먼저 실행한 뒤 예매를 INSERT한다. 드물게 데드락 희생자가 돼도 재시도 대상에 넣었다.

## 같은 요청에 전략마다 SOLD_OUT과 ALREADY_RESERVED가 다르게 나옴 (2단계)
- **문제:** 이미 예매한 회원이 재고가 모자랄 때 다시 요청하면, DB 전략은 재고를 먼저 봐서 `SOLD_OUT`, Lua 전략은 중복을 먼저 봐서 `ALREADY_RESERVED`를 줬다.
- **해결:** 전략을 부르기 전에 서비스에서 "이미 예매했는지"를 한 번 조회해 항상 `ALREADY_RESERVED`가 먼저 나오게 했다. 동시에 들어온 요청은 여전히 UNIQUE가 막는다. 재시도하는 회원이 락을 잡지 않는 효과도 있다.

## Hibernate가 enum을 MySQL ENUM 타입으로 기대해 validate 실패 위험 (2단계)
- **원인:** Hibernate 6.2+는 MySQL에서 `@Enumerated(STRING)`을 네이티브 `ENUM(...)`으로 매핑한다. 스키마는 `VARCHAR + CHECK`라 `ddl-auto=validate`가 타입 불일치로 볼 수 있다.
- **해결:** enum 필드에 `@JdbcTypeCode(SqlTypes.VARCHAR)`를 붙였다.

## Redisson 4에서 접속 비밀번호 설정 위치가 바뀜 (2단계)
- **문제:** `SingleServerConfig.setPassword`·`setCredentialsResolver`가 deprecated 되었다.
- **해결:** Redisson 4 방식대로 최상위 `Config.setPassword`·`setUsername`에 설정했다. 접속 정보는 Spring의 `DataRedisConnectionDetails`에서 가져와 Testcontainers `@ServiceConnection`과도 같은 값을 쓴다.

## 1만 명 몰림에서 전략과 상관없이 1,708건이 연결 실패 (3단계)
- **문제:** 전략 5개 모두 회차마다 약 1,708건이 HTTP 0(연결 실패), 마지막 응답이 108초, TPS가 90 안팎으로 똑같았다.
- **원인:** Tomcat 기본값 `max-connections` 8,192 + `accept-count` 100. 10,000 − 8,192 − 100 = 1,708건은 연결조차 받지 못하고 SYN 재전송 끝에 끊겼다. 전략이 아니라 웹 서버 연결 한도를 잰 셈이었다.
- **해결:** `server.tomcat.max-connections: 20000`, `accept-count: 2000`, 컨테이너 `net.core.somaxconn: 4096`으로 올렸다. 가상 스레드라 연결 수를 늘려도 스레드 비용이 작다. 다시 측정하자 실패는 0건이었다.

## 커넥션 풀 대기 1만 건인데 풀을 늘려도 빨라지지 않음 (3단계)
- **문제:** 풀 10에서 Hikari 대기가 9,965까지 쌓여 풀이 병목처럼 보였다. 30으로 늘려도 TPS가 그대로였고 낙관적 락은 25% 느려졌다.
- **원인:** 앱 CPU가 이미 2코어 한도(약 200%)였다. 대기는 결과일 뿐이고, 늘어난 커넥션은 같은 등급 행 하나(hot row)의 락을 기다리는 데 쓰였다(행 락 대기 합 5~6배).
- **해결:** 풀은 10으로 두고, 병목을 볼 때 풀 대기만이 아니라 앱·DB CPU와 `Innodb_row_lock_*`를 같이 기록하도록 측정 스크립트를 고쳤다.

## mock-pg가 RestClient.Builder 빈이 없어 뜨지 않음 (4단계)
- **문제:** 웹훅 발송 클래스에 `RestClient.Builder`를 주입받게 하자 컨텍스트 로딩 테스트가 `NoSuchBeanDefinitionException`으로 실패했다.
- **원인:** Spring Boot 4는 자동 설정이 모듈로 쪼개져 있어, `spring-boot-starter-webmvc`만으로는 `RestClient.Builder` 자동 설정(restclient 모듈)이 들어오지 않는다.
- **해결:** 빌더를 주입받지 않고 `RestClient.create()` / `RestClient.builder()`로 직접 만들었다(타임아웃은 `JdkClientHttpRequestFactory`로 지정). 모듈 의존성은 늘리지 않았다.

## docker compose가 8080·8081 포트를 열지 못함 (4단계)
- **문제:** 지속 부하 스크립트가 앱을 다시 띄우자 `ports are not available: ... listen tcp 0.0.0.0:8080: bind: An attempt was made to access a socket in a way forbidden by its access permissions`. 8080을 쓰는 프로세스는 없었다.
- **원인:** Windows(Hyper-V/WinNAT)가 TCP 8048~8147을 예약 범위로 잡았다(`netsh interface ipv4 show excludedportrange protocol=tcp`). 예약 범위는 재부팅·WinNAT 재시작 때마다 바뀐다.
- **해결:** 호스트 포트를 환경 변수(`TICKETING_API_PORT`, `MOCK_PG_PORT`, `SETTLEMENT_BATCH_PORT`)로 바꿀 수 있게 하고 측정은 18080·18081로 했다. 기본 포트로 되돌리려면 관리자 PowerShell에서 `net stop winnat; net start winnat`을 실행한다.

## 300만 건 생성에서 reservation INSERT가 3,200 → 900건/초로 떨어짐 (5단계)
- **문제:** 같은 다중 행 INSERT인데 member는 초당 11만 건, payment는 9천 건, reservation만 초당 3,200건에서 시작해 300만 건 끝에는 760건까지 떨어졌다(39분). 배치 CPU는 1%, 커밋은 수천 번인데 로그 fsync는 251만 번이었다.
- **가린 방법:** 50만 건에서 한 번에 한 가지만 바꿔 3번씩 쟀다([측정](measurements/data-generation.md)). UNIQUE 검사 끔·리두 1GB는 그대로, 플러시 완화는 1.2배, **회원 FK 하나만 빼면 5.8배**, 버퍼 풀 512MB는 5.4배였다.
- **원인:** 예매마다 FK 검사가 회원 100만 명 중 아무나의 PK 페이지를 읽는다. member PK(83MB)가 128MB 버퍼 풀의 대부분을 차지하고, 무작위로 끼워 넣는 reservation 보조 인덱스 5개가 남은 자리를 다투다 페이지마다 동기 디스크 읽기가 났다. MySQL 8.4는 change buffer가 기본으로 꺼져 있어(`innodb_change_buffering=none`) UNIQUE가 아닌 인덱스도 읽어야 한다. fsync는 원인이 아니라 페이지를 내보낼 때 따라 나온 결과였다.
- **해결:** 버퍼 풀을 512MB로 올리고, 생성 작업의 연결에서만 FK 검사를 끈 뒤 작업 끝에 고아 행 검사 Step을 넣었다([ADR 0022](decisions/0022-buffer-pool-and-generation-fk.md)). 300만 건 작업이 45분 39초에서 7분 안팎으로 줄었다.
- **교훈:** 카운터 하나(fsync 251만)만 보고 리두 설정을 고쳤다면 효과가 없었다. 한 가지씩 바꿔 가려야 원인과 결과가 갈린다.

## 테스트에서 FK 검사가 연결 하나만 다시 켜짐 (5단계)
- **문제:** FK 검사를 끈 연결(`connection-init-sql`)로 고아 행을 일부러 넣는 테스트가 FK 위반으로 실패했다.
- **원인:** 테스트의 TRUNCATE 도우미가 끝에 `SET FOREIGN_KEY_CHECKS = 1`을 실행했다. 세션 변수라 풀로 돌아간 그 연결만 켜진 채 남고, 다음에 그 연결을 받은 쿼리만 FK 검사를 했다.
- **해결:** 도우미에서 되돌리는 줄을 뺐다. 세션 변수는 풀 전체가 같은 값을 갖게 `connection-init-sql`로만 바꾼다.

## 대사 결과를 파티션 4개가 동시에 upsert하자 데드락 (6단계)
- **문제:** 같은 날짜를 두 번째 대사할 때(모든 행이 이미 있음) 파티션 Step이 `Deadlock found when trying to get lock`으로 실패했다. 첫 실행(전부 새 행)은 통과했다.
- **원인:** `SHOW ENGINE INNODB STATUS`를 보니 두 트랜잭션 모두 **AUTO_INCREMENT PK의 끝(supremum)** 에 X next-key 락을 쥔 채 서로의 insert intention을 기다렸다. `ON DUPLICATE KEY UPDATE`는 새 id로 PK 끝에 넣어 보다가 보조 UNIQUE 키에서 중복을 만나면 그 행을 되돌리는데, 락은 남는다. 파티션 구간과 상관없이 모두 같은 지점(테이블 끝)에서 부딪힌다.
- **해결:** `reconciliation_result`의 PK를 자연 키 `(settle_date, pg_tx_id)`로 바꾸고(V6, id 삭제), 파티션을 거래 번호 구간으로 나눴다. 중복은 PK에서 바로 찾고, 파티션마다 PK의 자기 구간에만 쓴다([ADR 0023](decisions/0023-reconciliation-job.md)). 재시도로 덮지 않았다. 300만 건 재실행은 모든 청크가 충돌이라 재시도로는 끝나지 않을 수 있다.
- **교훈:** 멱등성 테스트는 "두 번째 실행"이 첫 실행과 다른 코드 경로(INSERT 대신 UPDATE)를 탄다. 첫 실행만 보면 못 찾는다.

## 재시작한 파티션이 지난 실행의 구간을 그대로 씀 (6단계, 예방)
- **문제:** 멈춘 Job을 고친 파일로 재시작하면 파티션 Step을 처음부터 다시 해야 하는데(`allowStartIfComplete`), Spring Batch 6 `SimpleStepExecutionSplitter`는 같은 이름의 파티션이 지난 실행에 있으면 Partitioner가 새로 만든 컨텍스트 대신 **지난 실행의 컨텍스트**(id 구간, Reader가 읽은 위치)를 넣는다. 다시 적재해 늘어난 줄은 대사되지 않고, 읽은 위치까지 저장돼 있으면 한 줄도 안 읽는다.
- **해결:** 파티션 이름에 JobExecution id를 붙이고(`e12-p0`), Reader는 `saveState(false)`로 위치를 저장하지 않는다. 결과가 upsert라 처음부터 다시 읽어도 건수가 늘지 않는다. 테스트가 재시작 실행의 파티션 이름과 결과 건수(1,002건 그대로)를 확인한다.

## 같은 Job이 한 시간 사이에 3.4배 빨라짐 (6단계, 측정)
- **문제:** 청크 1,000으로 잰 대사 Job이 12:39·13:14에는 443~493초, 13:36에는 132초였다. 코드·설정·데이터는 같다. 앞의 값으로 청크 5,000(115초)과 비교하면 4배 개선처럼 보였다.
- **원인:** 처음 측정 때 COMMIT 한 번이 평균 32.6ms로 디스크 쓰기 자체가 느렸다. 직전 실험들로 수십 GB를 써 SSD 쓰기 캐시가 바닥났던 것으로 보지만 확인은 못 했다.
- **해결:** 비교는 같은 시간대에 두 값을 번갈아 여러 번 재고 중앙값만 쓴다(1,000 vs 5,000 7회 → 적재 −24%). 따로 잰 값끼리는 비교하지 않는다([측정](measurements/reconciliation.md)).

## settlement_detail도 재실행에서 데드락이 나는 구조였음 (7단계, 예방)
- **문제:** V2의 `settlement_detail`은 AUTO_INCREMENT PK에 `UNIQUE(payment_id, line_type)`이 따로 있어, 6단계에서 데드락을 낸 `reconciliation_result`와 구조가 같았다. 파티션 8개가 1,000행씩 160청크를 동시에 upsert하게 해 보니 첫 실행은 0건, 재실행은 133건이 데드락이었다.
- **해결:** Step을 만들기 전에 V7에서 PK를 `(pg_tx_id, line_type)`으로 바꿨다. 같은 실험에서 두 번 다 0건이다([ADR 0030](decisions/0030-settlement-detail-key.md)).

## @SpringBatchTest가 테스트 도우미 메서드를 마음대로 부름 (7단계)
- **문제:** 테스트 클래스에 `StepExecution step(JobExecution, String)` 도우미를 두자 모든 테스트가 시작 전에 `StepScopeTestExecutionListener`의 `IllegalArgumentException`으로 실패했다.
- **원인:** `@SpringBatchTest`가 켜는 리스너는 `StepExecution`·`JobExecution`을 돌려주는 메서드를 찾아 테스트마다 호출하고, 그 결과를 스코프로 쓴다. 이름과 상관없이 반환 타입으로 고른다.
- **해결:** Job을 돌리는 도우미가 `JobExecution` 대신 `Collection<StepExecution>`을 돌려주게 했다.

## 정산 측정이 갑자기 1.5~1.8배 느려짐 (7단계, 측정)
- **문제:** 같은 판매 Step(300만 건, 단일 5,000)이 81~88초에서 111~152초로 늘었다. 코드·설정·데이터는 같았고 MySQL을 다시 시작하자 빨라져서 재시작이 해결책처럼 보였다.
- **가린 방법:** 재시작 전, 재시작 후, 재시작 없이 14회 연속 돌린 뒤, 다시 재시작한 후, Windows에서 같은 SSD에 136MB/s로 쓰는 동안을 같은 조합으로 쟀다([측정](measurements/settlement.md#같은-조합이-1518배-느려진-원인)). 연속으로 돌려도 80초 안팎 그대로였고, SSD에 쓰는 동안만 141초로 느려졌다. 스왑은 빠를 때 오히려 더 컸다.
- **원인:** 다른 프로그램이 같은 SSD에 쓰면 COMMIT의 fsync가 밀린다(평균 4ms → 23ms). 처음 느려진 시각은 Visual Studio·.NET SDK 설치, Unity 실행과 겹친다. 그때의 디스크 쓰기량 기록은 없어 정황 근거다.
- **해결:** 잴 때는 설치·Unity처럼 디스크를 쓰는 일을 멈춘다. COMMIT 평균을 같이 기록해 평소보다 크면 그 측정은 버린다. 코드와 MySQL 설정은 바꾸지 않았다.
- **교훈:** 재시작하고 빨라졌다고 재시작이 원인을 없앤 것은 아니다. 재시작하지 않은 쪽도 다시 재고, 의심되는 원인을 일부러 일으켜 봐야 안다.

## 자동 취소된 결제가 지급액에 남고 검산도 통과함 (8단계)
- **문제:** 승인과 예매 만료가 겹치면 PG 결제를 자동 취소하는데, 그 결제가 기획사 지급액에 남았다. 10만 원 3건(정상, 환불, 자동 취소)의 지급액이 92,500원이 아니라 185,000원이었고 검산 7개는 모두 `SAME`이었다. 리포트에는 "PG에만 있는 환불 1"로만 나왔다.
- **원인:** 자동 취소는 `refund` 기록을 남기지 않는데, 환불 줄은 `refund`가 있어야 만들었다. 검산 SQL도 같은 조건을 써서 같이 틀렸다. 생성한 300만 건에는 자동 취소가 0건이라 드러나지 않았다.
- **해결:** `refund` 없이 `CANCELLED`인 결제도 PG 취소 줄이 있으면 뺀다. 배치, 리포트, 검산 SQL을 모두 바꿨다([ADR 0027](decisions/0027-refund-needs-both-sides.md)). 300만 건의 환불 줄 71,990건과 지급액 합계는 바뀌지 않는다.
- **교훈:** 검산을 다른 코드로 써도 가정이 같으면 같은 오류를 놓친다.

## 낙관적 락·Redisson 전략에서 돌아온 재고가 사라짐 (8단계)
- **문제:** 예매 100건과 취소 100건을 동시에 보내면 남은 재고가 200이어야 하는데 낙관적 락은 195, Redisson은 194였다. 덜 팔리는 쪽이고, 기본 전략(조건부 UPDATE)은 맞았다.
- **원인:** 두 전략은 읽은 재고에서 뺀 값을 저장한다. 재고 반환 UPDATE가 `version`을 올리지 않아, 그 사이 돌아온 재고를 알아채지 못하고 덮어썼다. Redisson 락은 예매끼리만 막고 반환은 막지 않는다.
- **해결:** 반환도 `version`을 올린다. 그러면 Redisson에서도 충돌이 나므로 락을 쥔 채 다시 읽게 했다. 전략 5개 모두 같은 테스트를 통과한다.
