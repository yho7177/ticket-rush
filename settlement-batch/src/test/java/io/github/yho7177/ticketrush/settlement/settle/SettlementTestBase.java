package io.github.yho7177.ticketrush.settlement.settle;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;

import io.github.yho7177.ticketrush.settlement.reconcile.PgFileLine;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.batch.core.BatchStatus;
import org.springframework.batch.core.job.Job;
import org.springframework.batch.core.job.JobExecution;
import org.springframework.batch.core.job.parameters.JobParametersBuilder;
import org.springframework.batch.core.scope.context.StepSynchronizationManager;
import org.springframework.batch.core.step.StepExecution;
import org.springframework.batch.infrastructure.item.database.JdbcBatchItemWriter;
import org.springframework.batch.test.JobOperatorTestUtils;
import org.springframework.batch.test.JobRepositoryTestUtils;
import org.springframework.batch.test.context.SpringBatchTest;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.dao.CannotAcquireLockException;
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;
import org.testcontainers.mysql.MySQLContainer;

/**
 * 결제 300건으로 nightlySettlementJob을 실제 MySQL에서 돌려 정산 Step의 결과를 본다.
 * <pre>
 * 기획사 = id % 3 + 1 (수수료율 5%, 7%, 12.34%), 금액 = 10,001 + id × 37원
 * 1~10   같은 날 환불(우리·PG 모두)   MATCHED → SALE 줄과 REFUND 줄
 * 11~13  다음 날 환불(우리·PG 모두)   MATCHED → 다음 날 정산에 REFUND 줄
 * 14     다음 날 PG 취소 줄만 있음     MATCHED → 차감하지 않음(우리 결제는 승인 상태 그대로)
 * 15     다음 날 우리 환불만 있음      MATCHED → 차감하지 않음
 * 20     PG 금액이 100원 많음         AMOUNT_MISMATCH → 정산하지 않음(다음 날 환불도 차감하지 않음)
 * 21     PG 파일에 없음               MISSING_IN_PG   → 정산하지 않음
 * 나머지                              MATCHED
 * </pre>
 * 10과 13은 만료된 예매의 결제가 자동 취소된 것이다. 결제는 CANCELLED지만 refund 기록이 없다(ADR 0027).
 */
@SpringBatchTest
@SpringBootTest(properties = {
        // 298건 = 파티션 8개 × 37~38건, 파티션마다 6청크이고 마지막 청크는 꽉 차지 않는다
        "settlement.chunk-size=7",
        // 테스트가 02:00에 돌아도 야간 실행이 끼어들지 않는다
        "settlement.cron=-",
})
@AutoConfigureMockMvc
abstract class SettlementTestBase {

    /** 하위 클래스가 같은 JVM에서 이어 돌아도 Spring 컨텍스트와 함께 계속 쓴다. 컨테이너는 JVM이 끝나면 지워진다 */
    @ServiceConnection
    static final MySQLContainer mysql = new MySQLContainer("mysql:8.4")
            .withUrlParam("rewriteBatchedStatements", "true");

    static {
        mysql.start();
    }

    /** 테스트 클래스들이 다른 JVM에서 동시에 돌아도 서로의 PG 파일을 읽지 않게 JVM마다 폴더를 따로 쓴다 */
    static final Path PG_FILES = Path.of("build/test-settle-pg-files", String.valueOf(ProcessHandle.current().pid()));

    @DynamicPropertySource
    static void pgFiles(DynamicPropertyRegistry registry) {
        registry.add("reconciliation.pg-files-dir", PG_FILES::toString);
    }

    static final LocalDate D = LocalDate.of(2026, 11, 30);
    static final LocalDate NEXT = D.plusDays(1);
    static final int PAYMENTS = 300;
    static final long MATCHED = 298;
    static final long SAME_DAY_REFUNDS = 10;

    @Autowired
    JobOperatorTestUtils jobs;
    @Autowired
    JobRepositoryTestUtils jobRepositoryTestUtils;
    @Autowired
    JdbcTemplate jdbc;
    @Autowired
    MockMvc mvc;
    @Autowired
    MeterRegistry registry;
    @Autowired
    SettlementReporter reporter;
    @MockitoSpyBean
    JdbcBatchItemWriter<SettlementLine> settlementLineWriter;

    @BeforeEach
    void setUp(@Autowired @Qualifier("nightlySettlementJob") Job job) throws IOException {
        jobs.setJob(job);
        clear();
        if (jdbc.queryForObject("SELECT COUNT(*) FROM payment", Long.class) == 0) {
            seed();
        }
        writePgFile();
    }

    Collection<StepExecution> run() throws Exception {
        return run(D, BatchStatus.COMPLETED);
    }

    /** @SpringBatchTest는 JobExecution·StepExecution을 돌려주는 메서드를 테스트마다 스스로 부른다. 그래서 목록으로 돌려준다 */
    Collection<StepExecution> run(LocalDate date, BatchStatus expected) throws Exception {
        JobExecution execution = jobs.startJob(
                new JobParametersBuilder().addString("targetDate", date.toString()).toJobParameters());
        assertThat(execution.getStatus()).isEqualTo(expected);
        return execution.getStepExecutions();
    }

    /** 이번 실행에서 돈 saleDetailStep 파티션별 읽은 건수 */
    static Map<String, Long> workers(Collection<StepExecution> steps) {
        return steps.stream().filter(s -> s.getStepName().startsWith("saleDetailWorker:"))
                .collect(Collectors.toMap(s -> s.getStepName().substring("saleDetailWorker:".length()),
                        StepExecution::getReadCount));
    }

    /** 지금 스레드가 돌리는 파티션 이름 */
    static String partition() {
        String step = StepSynchronizationManager.getContext().getStepName();
        return step.substring(step.indexOf(':') + 1);
    }

    List<String> savedIn(List<String> pgTxIds) {
        return jdbc.queryForList("SELECT pg_tx_id FROM settlement_detail WHERE pg_tx_id BETWEEN ? AND ? ORDER BY pg_tx_id",
                String.class, pgTxIds.getFirst(), pgTxIds.getLast());
    }

    /** 기획사, gross, 플랫폼 수수료, PG 수수료, net */
    List<Long> line(long paymentId) {
        return line(paymentId, "SALE");
    }

    List<Long> line(long paymentId, String type) {
        return jdbc.queryForObject("""
                SELECT organizer_id, gross_amount, platform_fee, pg_fee, net_amount
                  FROM settlement_detail WHERE payment_id = ? AND line_type = ?""",
                (rs, i) -> List.of(rs.getLong(1), rs.getLong(2), rs.getLong(3), rs.getLong(4), rs.getLong(5)), paymentId, type);
    }

    /** 판매, 환불, 플랫폼 수수료, PG 수수료, 지급액, 상태 */
    List<Object> settlement(LocalDate date, long organizerId) {
        return jdbc.queryForObject("""
                SELECT total_sales, total_refunds, platform_fee, pg_fee, payout_amount, status
                  FROM settlement WHERE settle_date = ? AND organizer_id = ?""",
                (rs, i) -> List.of(rs.getLong(1), rs.getLong(2), rs.getLong(3), rs.getLong(4), rs.getLong(5), rs.getString(6)),
                date, organizerId);
    }

    List<Long> refundedPayments(LocalDate date) {
        return jdbc.queryForList("""
                SELECT payment_id FROM settlement_detail WHERE settle_date = ? AND line_type = 'REFUND'
                 ORDER BY payment_id""", Long.class, date);
    }

    Map<String, Object> fingerprint() {
        return jdbc.queryForMap("""
                SELECT COUNT(*) AS line_count, SUM(net_amount) AS net_sum,
                       BIT_XOR(CRC32(CONCAT_WS('|', settle_date, pg_tx_id, organizer_id, payment_id, line_type,
                               gross_amount, platform_fee, pg_fee, net_amount))) AS checksum
                  FROM settlement_detail""");
    }

    /** p2의 쓰기를 앞에서부터 n번 실패시킨다. MySQL 데드락처럼 이미 쓴 것까지 트랜잭션 전체를 롤백한 뒤 예외를 낸다 */
    AtomicInteger deadlocksInP2(int n) throws Exception {
        AtomicInteger failures = new AtomicInteger();
        doAnswer(call -> {
            Object result = call.callRealMethod();
            if (partition().equals("p2") && failures.get() < n) {
                failures.incrementAndGet();
                jdbc.execute("ROLLBACK");
                throw new CannotAcquireLockException("일부러 낸 데드락");
            }
            return result;
        }).when(settlementLineWriter).write(any());
        return failures;
    }

    List<String> skips() {
        return jdbc.queryForList("""
                SELECT CONCAT_WS(' ', step_name, item_key, phase, error_type) FROM batch_skip_log
                 WHERE settle_date = ? ORDER BY item_key""", String.class, D);
    }

    /** 결과와 Batch 기록을 지워 처음 상태로 만든다 */
    void clear() {
        jobRepositoryTestUtils.removeJobExecutions();
        for (String table : List.of("batch_skip_log", "settlement", "settlement_detail", "reconciliation_result", "pg_transaction")) {
            jdbc.execute("TRUNCATE TABLE " + table);
        }
    }

    /** 마지막 reportStep이 지표로 남긴 건수(0은 뺀다) */
    Map<ReportItem, Long> report() {
        return Arrays.stream(ReportItem.values())
                .filter(item -> reportGauge(item) != 0)
                .collect(Collectors.toMap(item -> item, this::reportGauge));
    }

    long reportGauge(ReportItem item) {
        return (long) registry.get("settlement.report").tag("item", item.name()).gauge().value();
    }

    Map<String, Double> stepItems() {
        return registry.get("settlement.step.items").counters().stream()
                .collect(Collectors.toMap(c -> c.getId().getTag("step"), Counter::count));
    }

    /** 이월 없이 확정(또는 지급)된 것으로 만든다. 지급액이 양수인 행에만 쓴다 */
    void lock(long organizerId, String status) {
        jdbc.update("""
                UPDATE settlement SET status = ?, carry_in = 0, final_payout = payout_amount, carry_out = 0,
                                      confirmed_at = NOW(6), paid_at = IF(? = 'PAID', NOW(6), NULL)
                 WHERE organizer_id = ?""", status, status, organizerId);
    }

    List<String> settlementCheck(LocalDate date) throws IOException {
        return check("settlement-check.sql", date);
    }

    List<String> carryoverCheck() throws IOException {
        return check("carryover-check.sql", D);
    }

    /** data-gen의 검산 SQL을 그대로 돌린다. "항목: 기대 실제 SAME|DIFF" */
    private List<String> check(String file, LocalDate date) throws IOException {
        String sql = Files.readString(Path.of("../data-gen", file)).strip().replaceFirst(";$", "");
        return jdbc.execute((ConnectionCallback<List<String>>) connection -> {
            try (Statement statement = connection.createStatement()) {
                statement.execute("SET @settle_date = '" + date + "'");
                List<String> rows = new ArrayList<>();
                try (ResultSet rs = statement.executeQuery(sql)) {
                    while (rs.next()) {
                        rows.add("%s: %s %s %s".formatted(rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4)));
                    }
                }
                return rows;
            }
        });
    }

    static String txId(long id) {
        return "pg_20261130_%09d".formatted(id);
    }

    static long amount(long id) {
        return 10_001 + id * 37;
    }

    void seed() {
        jdbc.update("""
                INSERT INTO organizer (id, name, platform_fee_rate, created_at)
                VALUES (1, 'A', 0.0500, NOW(6)), (2, 'B', 0.0700, NOW(6)), (3, 'C', 0.1234, NOW(6))""");
        jdbc.update("""
                INSERT INTO event (id, organizer_id, title, venue, starts_at, sale_starts_at, sale_ends_at, status)
                SELECT id, id, '공연', '공연장', '2026-12-24 19:00', '2026-11-01', '2026-12-23', 'OPEN' FROM organizer""");
        jdbc.update("""
                INSERT INTO ticket_grade (id, event_id, name, price, total_quantity, remaining_quantity)
                SELECT id, id, 'R', 10000, 2000, 1000 FROM event""");
        String ids = "WITH RECURSIVE s AS (SELECT 1 AS id UNION ALL SELECT id + 1 FROM s WHERE id < " + PAYMENTS + ") ";
        jdbc.update("INSERT INTO member (id, email, name, created_at) " + ids
                + "SELECT id, CONCAT('m', id, '@test.io'), 'm', NOW(6) FROM s");
        jdbc.update("""
                INSERT INTO reservation (id, event_id, ticket_grade_id, member_id, quantity, status, expires_at,
                                         idempotency_key, created_at) %s
                SELECT id, id %% 3 + 1, id %% 3 + 1, id, 1, 'CONFIRMED', '2026-11-30 23:00', CONCAT('t-', id), '2026-11-30 09:00'
                  FROM s""".formatted(ids));
        jdbc.update("""
                INSERT INTO payment (id, reservation_id, pg_tx_id, amount, status, approved_at, cancelled_at, created_at) %s
                SELECT id, id, CONCAT('pg_20261130_', LPAD(id, 9, '0')), 10001 + id * 37,
                       IF(id <> 14 AND id <= 15 OR id = 20, 'CANCELLED', 'APPROVED'), '2026-11-30 10:00',
                       CASE WHEN id <= 10 THEN '2026-11-30 20:00' WHEN id = 14 THEN NULL
                            WHEN id <= 15 OR id = 20 THEN '2026-12-01 09:00' END, '2026-11-30 09:00'
                  FROM s""".formatted(ids));
        jdbc.update("""
                INSERT INTO refund (payment_id, amount, pg_refund_tx_id, reason, refunded_at)
                SELECT id, amount, CONCAT('pgc_', id), '테스트', cancelled_at FROM payment
                 WHERE cancelled_at IS NOT NULL AND id NOT IN (10, 13)""");
    }

    static void writePgFile() throws IOException {
        writePgFile(Set.of());
    }

    /** badFee에 든 결제는 PG 수수료를 결제금액보다 크게 쓴다 */
    static void writePgFile(Set<Long> badFee) throws IOException {
        StringBuilder out = new StringBuilder(PgFileLine.HEADER).append('\n');
        for (long id = 1; id <= PAYMENTS; id++) {
            if (id == 21) {
                continue;
            }
            long pgAmount = amount(id) + (id == 20 ? 100 : 0);
            out.append("%s,APPROVE,,%d,%d,%d,2026-11-30T10:00\n".formatted(txId(id), id, pgAmount,
                    badFee.contains(id) ? pgAmount + 1 : pgAmount * 25 / 1000));
            if (id <= 10) {
                out.append("%s,CANCEL,pgc_%d,%d,%d,0,2026-11-30T20:00\n".formatted(txId(id), id, id, pgAmount));
            }
        }
        Files.createDirectories(PG_FILES);
        Files.writeString(PG_FILES.resolve("pg-transactions-" + D + ".csv"), out);
        // 다음 날 파일에는 지난 결제의 취소 줄만 있다
        StringBuilder next = new StringBuilder(PgFileLine.HEADER).append('\n');
        for (long id : new long[] {11, 12, 13, 14, 20}) {
            next.append("%s,CANCEL,pgc_%d,%d,%d,0,2026-12-01T09:00\n".formatted(txId(id), id, id, amount(id)));
        }
        Files.writeString(PG_FILES.resolve("pg-transactions-" + NEXT + ".csv"), next);
    }
}
