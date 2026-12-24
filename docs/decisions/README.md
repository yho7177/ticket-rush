# 설계 결정 기록 (ADR)

프로젝트를 진행하며 내린 설계 결정을 결정 · 이유 · 대가 순으로 짧게 남긴다. 번호는 결정한 순서다.

| 번호 | 결정 |
|---|---|
| [0001](0001-spring-boot-4.md) | Spring Boot 3.5 대신 4.1 |
| [0002](0002-monorepo-separate-runtime.md) | API·배치 한 저장소, 실행은 분리 |
| [0003](0003-flyway-schema.md) | 스키마·Batch 메타를 Flyway로 관리 |
| [0004](0004-fixed-container-resources.md) | 측정 전부터 컨테이너 자원 고정 |
| [0005](0005-no-payment-fk-in-settlement.md) | 정산 테이블에 payment FK 없음 |
| [0006](0006-money-types.md) | 금액 BIGINT, 수수료율 DECIMAL |
| [0007](0007-fee-calculation.md) | 수수료는 BigDecimal로 계산, 원 미만 내림 |
| [0008](0008-observability-provisioning.md) | 관측 설정은 파일·provisioning, 대시보드는 직접 작성 |
| [0009](0009-ci-java-25.md) | CI는 Java 25로 gradle build |
| [0010](0010-shared-dockerfile-profiles.md) | 공용 Dockerfile 하나, local/docker 프로필 |
| [0011](0011-two-layer-stock-defense.md) | 재고 2단 방어(Redis 선차감 + DB 마지막 방어선), 어긋나도 덜 팔리게 |
| [0012](0012-pluggable-stock-strategies.md) | 재고 전략 5개를 설정으로 교체, 기본 conditional |
| [0013](0013-event-status.md) | 공연 상태 OPEN/CLOSED 추가 (설계 문서와 다름, 스키마 변경 없음) |
| [0014](0014-load-test-environment.md) | 부하 테스트 환경: compose k6, 별도 DB, G1·자원 고정, 풀 10 유지 |
| [0015](0015-payment-flow.md) | 결제: READY 먼저, PG 호출은 트랜잭션 밖, 응답·웹훅·만료는 조건부 UPDATE로 한쪽만 |
| [0016](0016-payment-schema-v4.md) | V4: payment.pg_tx_id NULL 허용, created_at 추가 |
| [0017](0017-idempotency-filter.md) | 결제·환불·취소 Idempotency-Key는 필터 + Redis 24시간 (인터셉터 아님) |
| [0018](0018-rebooking.md) | 만료·취소·환불 뒤 다시 예매 허용 (V5: 판매 중 예매만 회원당 1건) |
| [0019](0019-pg-transaction-file.md) | mock-pg 메모리 원장 + 날짜별 거래 CSV, 취소 수수료 0 |
| [0020](0020-data-generation-job.md) | 데이터 생성은 Spring Batch 작업, 행마다 시드를 섞은 Random, id 직접 지정, 별도 DB |
| [0021](0021-pg-file-generator.md) | PG 거래 파일·정답지는 mock-pg가 우리 승인 결제 CSV로 생성, 불일치는 설정값 비율 |
| [0022](0022-buffer-pool-and-generation-fk.md) | MySQL 버퍼 풀 512MB, 생성 작업의 연결에서만 FK 검사 끔(끝에 고아 행 검사) |
| [0023](0023-reconciliation-job.md) | 대사 Job: 적재 → PG 기준 대사(거래 번호 구간 파티션) → 우리 기준 대사, 결과는 거래당 한 행 upsert(V6) |
| [0024](0024-reconciliation-halt-and-restart.md) | 불일치 1% 초과는 정산 전에 FAILED, 재시작은 처음부터, 실행은 떠 있는 서버 + 명령줄 |
| [0025](0025-reconciliation-chunk-5000.md) | 대사 Job 청크를 로드맵의 1,000에서 측정으로 5,000으로 바꿈(적재 −24%) |
| [0026](0026-sale-and-refund-lines.md) | 같은 날 환불돼도 SALE·REFUND 두 줄, 환불 줄은 SALE 줄을 그대로 뒤집음 |
| [0027](0027-refund-needs-both-sides.md) | 환불 차감은 우리 환불 기록과 PG 취소 줄이 둘 다 있을 때만 |
| [0028](0028-negative-payout.md) | 음수 지급액은 그대로 저장, 이월은 8단계(0033) |
| [0029](0029-settlement-restart-resume.md) | 정산 Step 재시작은 커밋된 청크 다음부터 이어 하기(대사 Step과 다름) |
| [0030](0030-settlement-detail-key.md) | settlement_detail PK를 (pg_tx_id, line_type)으로(V7), 파티션 재실행 데드락 방지 |
| [0031](0031-settlement-retry-and-skip.md) | 정산 재시도·skip: 일시 오류 3번, 데이터 오류는 batch_skip_log 기준 Job 전체 100건까지 |
| [0032](0032-nightly-scheduler-and-recovery.md) | 야간 정산은 앱 안 스케줄러(02:00 서울, D-1), 강제 종료로 묶인 실행은 운영자가 recover API로 복구 |
| [0033](0033-carryover-at-confirm.md) | 음수 지급액은 정산을 확정할 때 이월(V8), 확정·지급 표시는 관리자 API |
