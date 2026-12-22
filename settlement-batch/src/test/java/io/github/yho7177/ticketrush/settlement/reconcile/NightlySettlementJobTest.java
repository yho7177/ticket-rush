package io.github.yho7177.ticketrush.settlement.reconcile;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.io.IOException;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.LongStream;

import io.github.yho7177.ticketrush.domain.settlement.ReconciliationResultType;
import io.micrometer.core.instrument.MeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.batch.core.BatchStatus;
import org.springframework.batch.core.ExitStatus;
import org.springframework.batch.core.job.Job;
import org.springframework.batch.core.job.JobExecution;
import org.springframework.batch.core.job.parameters.InvalidJobParametersException;
import org.springframework.batch.core.job.parameters.JobParameters;
import org.springframework.batch.core.job.parameters.JobParametersBuilder;
import org.springframework.batch.core.launch.JobInstanceAlreadyCompleteException;
import org.springframework.batch.core.step.StepExecution;
import org.springframework.batch.test.JobOperatorTestUtils;
import org.springframework.batch.test.JobRepositoryTestUtils;
import org.springframework.batch.test.context.SpringBatchTest;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.mysql.MySQLContainer;

/**
 * 작은 고정 데이터(우리 승인 결제 1,000건 + 일부러 넣은 불일치 8건)로 nightlySettlementJob 전체를 실제 MySQL에서 돌린다.
 * <pre>
 * 결제 id   우리                         PG 파일(2026-11-30)            기대 결과
 * 1~5      같은 날 환불                  승인 + 같은 날 취소            MATCHED
 * 6~8      다음 날 환불                  승인만(취소는 다음 날 파일)     MATCHED
 * 10, 11   승인                         금액 +100 / −2,900원           AMOUNT_MISMATCH
 * 12       승인                         없음                           MISSING_IN_PG
 * 13       승인                         승인 + 같은 날 취소            STATUS_MISMATCH
 * 14       같은 날 환불                  승인만                         STATUS_MISMATCH
 * 15       FAILED(PG 응답을 못 받음)      승인                           STATUS_MISMATCH
 * 없음     —                            우리에게 없는 주문 2건          MISSING_IN_OURS
 * 나머지   승인                         승인                           MATCHED
 * </pre>
 * 전체 결과 1,002건 중 불일치 8건(0.8%)이라 판정을 통과한다. 결제 900~919의 승인 줄을 빼면 28건(2.8%)이라 멈춘다.
 * 검산은 3백만 건 측정과 같은 SQL(data-gen/reconciliation-check.sql)로 한다.
 */
@SpringBatchTest
@SpringBootTest(properties = {
        "reconciliation.pg-files-dir=build/test-pg-files",
        "reconciliation.grid-size=3",
        "reconciliation.chunk-size=100",
})
@AutoConfigureMockMvc
@Testcontainers(disabledWithoutDocker = true)
class NightlySettlementJobTest {

    @Container
    @ServiceConnection
    static MySQLContainer mysql = new MySQLContainer("mysql:8.4")
            .withUrlParam("rewriteBatchedStatements", "true");

    static final LocalDate D = LocalDate.of(2026, 11, 30);
    static final Path PG_DIR = Path.of("build/test-pg-files");
    static final int PAYMENTS = 1_000;
    static final long EXPECTED_MATCHED = 994;
    static final Set<Long> DROPPED = LongStream.rangeClosed(900, 919).boxed().collect(Collectors.toSet());

    @Autowired
    JobOperatorTestUtils jobs;
    @Autowired
    JobRepositoryTestUtils jobRepositoryTestUtils;
    @Autowired
    JdbcTemplate jdbc;
    @Autowired
    MeterRegistry meterRegistry;
    @Autowired
    MockMvc mvc;

    @BeforeEach
    void setUp(@Autowired @Qualifier("nightlySettlementJob") Job job) throws IOException {
        jobs.setJob(job);
        jobRepositoryTestUtils.removeJobExecutions();
        jdbc.execute("TRUNCATE TABLE reconciliation_result");
        jdbc.execute("TRUNCATE TABLE pg_transaction");
        jdbc.execute("TRUNCATE TABLE settlement_detail");
        jdbc.execute("TRUNCATE TABLE settlement");
        if (jdbc.queryForObject("SELECT COUNT(*) FROM payment", Long.class) == 0) {
            seedPayments();
        }
        writePgFile(Set.of());
    }

    @Test
    void 결과가_정답지와_같고_정산_Step까지_간다() throws Exception {
        JobExecution execution = jobs.startJob(params(D));

        assertThat(execution.getStatus()).isEqualTo(BatchStatus.COMPLETED);
        assertThat(stepNames(execution)).contains("pgFileLoadStep", "pgSideReconcileStep", "ourSideReconcileStep",
                "saleDetailStep");
        // 파티션 3개가 PG 승인 줄 1,001개를 나눠 읽었다
        List<StepExecution> partitions = execution.getStepExecutions().stream()
                .filter(s -> s.getStepName().startsWith("pgSideReconcileWorker:")).toList();
        assertThat(partitions).hasSize(3);
        assertThat(partitions.stream().mapToLong(StepExecution::getReadCount).sum()).isEqualTo(1_001);

        assertThat(counts()).containsExactlyInAnyOrderEntriesOf(Map.of(
                ReconciliationResultType.MATCHED, EXPECTED_MATCHED,
                ReconciliationResultType.AMOUNT_MISMATCH, 2L,
                ReconciliationResultType.MISSING_IN_PG, 1L,
                ReconciliationResultType.MISSING_IN_OURS, 2L,
                ReconciliationResultType.STATUS_MISMATCH, 3L));
        assertThat(answerKeyCheck()).allSatisfy(row -> assertThat(row.get("result")).as(row.toString()).isEqualTo("SAME"));
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM pg_transaction WHERE settle_date = ?", Long.class, D))
                .isEqualTo(1_001 + 6);  // 승인 1,001줄 + 같은 날 취소 6줄
        assertThat(meterRegistry.get("settlement.reconciliation.mismatch.ratio").gauge().value())
                .isEqualTo(BigDecimal.valueOf(8).divide(BigDecimal.valueOf(1_002), 6, RoundingMode.HALF_UP).doubleValue());

        // 관리자 조회: 유형별 건수, 불일치 목록(거래 번호 순 키셋 페이지), 마지막 Job 실행
        mvc.perform(get("/api/admin/reconciliations").param("date", D.toString()).param("size", "5"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.total").value(1_002))
                .andExpect(jsonPath("$.mismatches").value(8))
                .andExpect(jsonPath("$.mismatchRatio").value(0.007984))
                .andExpect(jsonPath("$.counts.MATCHED").value(994))
                .andExpect(jsonPath("$.counts.STATUS_MISMATCH").value(3))
                .andExpect(jsonPath("$.job.status").value("COMPLETED"))
                .andExpect(jsonPath("$.items.length()").value(5))
                .andExpect(jsonPath("$.items[0].pgTxId").value(txId(10)))
                .andExpect(jsonPath("$.items[0].resultType").value("AMOUNT_MISMATCH"))
                .andExpect(jsonPath("$.items[0].detail").value("PG 금액이 100원 많음"))
                .andExpect(jsonPath("$.nextAfterPgTxId").value(txId(14)));
        mvc.perform(get("/api/admin/reconciliations").param("date", D.toString()).param("size", "5")
                        .param("afterPgTxId", txId(14)))
                .andExpect(jsonPath("$.items[*].pgTxId").value(org.hamcrest.Matchers.contains(
                        txId(15), phantom(1), phantom(2))))
                .andExpect(jsonPath("$.nextAfterPgTxId").doesNotExist());
        mvc.perform(get("/api/admin/reconciliations").param("date", D.toString()).param("type", "MISSING_IN_OURS"))
                .andExpect(jsonPath("$.items.length()").value(2))
                .andExpect(jsonPath("$.items[0].paymentId").doesNotExist())
                .andExpect(jsonPath("$.items[0].pgAmount").value(50_000));
        // 완료된 날짜를 다시 실행하라고 하면 409
        mvc.perform(post("/api/admin/settlement-jobs").param("date", D.toString()))
                .andExpect(status().isConflict());
    }

    @Test
    void 불일치가_1퍼센트를_넘으면_정산_전에_멈추고_고친_파일로_재시작하면_정답과_같다() throws Exception {
        double haltedBefore = meterRegistry.get("settlement.reconciliation.halted").counter().count();
        writePgFile(DROPPED);

        JobExecution halted = jobs.startJob(params(D));

        assertThat(halted.getStatus()).isEqualTo(BatchStatus.FAILED);
        assertThat(halted.getExitStatus().getExitCode()).isEqualTo(ExitStatus.FAILED.getExitCode());
        assertThat(stepNames(halted)).contains("ourSideReconcileStep").doesNotContain("saleDetailStep");
        assertThat(counts().get(ReconciliationResultType.MISSING_IN_PG)).isEqualTo(21);
        assertThat(halted.getExecutionContext().getString(ReconciliationDecider.CONTEXT_KEY))
                .contains("decision=HALT", "mismatchRatio=0.027944");
        assertThat(meterRegistry.get("settlement.reconciliation.halted").counter().count()).isEqualTo(haltedBefore + 1);

        // PG가 빠진 줄을 채운 파일을 다시 보냈다 → 같은 targetDate로 재시작. 같은 JobInstance의 두 번째 실행이다
        writePgFile(Set.of());
        JobExecution restarted = jobs.startJob(params(D));

        assertThat(restarted.getStatus()).isEqualTo(BatchStatus.COMPLETED);
        assertThat(restarted.getJobInstance().getInstanceId()).isEqualTo(halted.getJobInstance().getInstanceId());
        assertThat(restarted.getId()).isNotEqualTo(halted.getId());
        // 세 Step은 완료됐어도 다시 돌았다(allowStartIfComplete). 파티션은 이번 실행 이름으로 새로 나뉘었다
        assertThat(stepNames(restarted)).contains("pgFileLoadStep", "saleDetailStep")
                .anyMatch(n -> n.startsWith("pgSideReconcileWorker:e" + restarted.getId() + "-"));
        // MISSING_IN_PG였던 20건이 MATCHED로 덮어써져 남은 행이 없다
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM reconciliation_result WHERE settle_date = ?", Long.class, D))
                .isEqualTo(1_002);
        assertThat(answerKeyCheck()).allSatisfy(row -> assertThat(row.get("result")).as(row.toString()).isEqualTo("SAME"));

        // 완료된 날짜는 다시 시작할 수 없다
        assertThatThrownBy(() -> jobs.startJob(params(D))).isInstanceOf(JobInstanceAlreadyCompleteException.class);
    }

    @Test
    void 같은_날짜를_다시_돌려도_결과_건수와_내용이_그대로다() throws Exception {
        assertThat(jobs.startJob(params(D)).getStatus()).isEqualTo(BatchStatus.COMPLETED);
        Map<String, Object> first = fingerprint();

        // 운영자가 메타데이터를 지우고 강제로 다시 돌린 경우: 적재·대사가 전부 덮어쓰기로 다시 실행된다
        jobRepositoryTestUtils.removeJobExecutions();
        JobExecution again = jobs.startJob(params(D));

        assertThat(again.getStatus()).isEqualTo(BatchStatus.COMPLETED);
        assertThat(fingerprint()).isEqualTo(first);
        assertThat(first.get("results")).isEqualTo(1_002L);
        assertThat(first.get("pg_rows")).isEqualTo(1_007L);
    }

    @Test
    void JobParameter는_targetDate_하나만_받는다() {
        assertThatThrownBy(() -> jobs.startJob(new JobParametersBuilder(params(D)).addString("attempt", "2")
                .toJobParameters()))
                .isInstanceOf(InvalidJobParametersException.class);
        assertThatThrownBy(() -> jobs.startJob(new JobParametersBuilder().addString("targetDate", "2026/11/30")
                .toJobParameters()))
                .isInstanceOf(InvalidJobParametersException.class);
    }

    @Test
    void PG_파일이_없으면_적재_Step에서_실패하고_대사하지_않는다() throws Exception {
        JobExecution execution = jobs.startJob(params(LocalDate.of(2026, 12, 9)));

        assertThat(execution.getStatus()).isEqualTo(BatchStatus.FAILED);
        assertThat(stepNames(execution)).containsExactly("pgFileLoadStep");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM reconciliation_result", Long.class)).isZero();
    }

    // ---------------------------------------------------------------- 도우미

    static JobParameters params(LocalDate date) {
        return new JobParametersBuilder().addString("targetDate", date.toString()).toJobParameters();
    }

    static List<String> stepNames(JobExecution execution) {
        return execution.getStepExecutions().stream().map(StepExecution::getStepName).toList();
    }

    Map<ReconciliationResultType, Long> counts() {
        Map<ReconciliationResultType, Long> counts = new LinkedHashMap<>();
        jdbc.query("SELECT result_type, COUNT(*) FROM reconciliation_result WHERE settle_date = ? GROUP BY result_type",
                rs -> {
                    counts.put(ReconciliationResultType.valueOf(rs.getString(1)), rs.getLong(2));
                }, D);
        return counts;
    }

    /** 결과 행 전체의 체크섬. id·reconciled_at처럼 실행마다 바뀌는 열은 뺀다 */
    Map<String, Object> fingerprint() {
        return jdbc.queryForMap("""
                SELECT (SELECT COUNT(*) FROM reconciliation_result WHERE settle_date = ?) AS results,
                       (SELECT BIT_XOR(CRC32(CONCAT_WS('|', pg_tx_id, IFNULL(payment_id, ''), result_type,
                               IFNULL(our_amount, ''), IFNULL(pg_amount, ''), IFNULL(our_status, ''),
                               IFNULL(pg_status, ''), IFNULL(detail, ''))))
                          FROM reconciliation_result WHERE settle_date = ?) AS result_checksum,
                       (SELECT COUNT(*) FROM pg_transaction WHERE settle_date = ?) AS pg_rows""",
                D, D, D);
    }

    /** 정답지를 answer_key에 넣고 data-gen/reconciliation-check.sql을 돌린다 */
    List<Map<String, Object>> answerKeyCheck() throws IOException {
        for (String statement : Files.readString(Path.of("../data-gen/answer-key-table.sql")).split(";")) {
            if (!statement.replaceAll("--[^\n]*", "").isBlank()) {
                jdbc.execute(statement);
            }
        }
        List<Object[]> rows = new ArrayList<>();
        rows.add(new Object[] {"AMOUNT_MISMATCH", txId(10), 10, amount(10), amount(10) + 100, "APPROVED", "APPROVED"});
        rows.add(new Object[] {"AMOUNT_MISMATCH", txId(11), 11, amount(11), amount(11) - 2_900, "APPROVED", "APPROVED"});
        rows.add(new Object[] {"MISSING_IN_PG", txId(12), 12, amount(12), null, "APPROVED", "ABSENT"});
        rows.add(new Object[] {"STATUS_MISMATCH", txId(13), 13, amount(13), amount(13), "APPROVED", "CANCELLED"});
        rows.add(new Object[] {"STATUS_MISMATCH", txId(14), 14, amount(14), amount(14), "CANCELLED", "APPROVED"});
        rows.add(new Object[] {"STATUS_MISMATCH", txId(15), 15, amount(15), amount(15), "FAILED", "APPROVED"});
        rows.add(new Object[] {"MISSING_IN_OURS", phantom(1), 900_000_000_001L, null, 50_000, "ABSENT", "APPROVED"});
        rows.add(new Object[] {"MISSING_IN_OURS", phantom(2), 900_000_000_002L, null, 77_000, "ABSENT", "APPROVED"});
        jdbc.batchUpdate("INSERT INTO answer_key VALUES (?, ?, ?, ?, ?, ?, ?)", rows);

        String check = Files.readString(Path.of("../data-gen/reconciliation-check.sql"));
        return jdbc.execute((ConnectionCallback<List<Map<String, Object>>>) con -> {
            try (Statement st = con.createStatement()) {
                st.execute("SET @settle_date = '" + D + "'");
                st.execute("SET @expected_matched = " + EXPECTED_MATCHED);
                List<Map<String, Object>> result = new ArrayList<>();
                try (ResultSet rs = st.executeQuery(check)) {
                    while (rs.next()) {
                        result.add(Map.of("check", rs.getString(1), "expected", rs.getLong(2),
                                "actual", rs.getLong(3), "result", rs.getString(4)));
                    }
                }
                return result;
            }
        });
    }

    static String txId(long id) {
        return "pg_20261130_%09d".formatted(id);
    }

    static String phantom(long seq) {
        return "pg_20261130_x%08d".formatted(seq);
    }

    static long amount(long id) {
        return 10_000 + id * 100;
    }

    static LocalDateTime approvedAt(long id) {
        return D.atTime(10, 0).plusSeconds(id);
    }

    /** 기획사 1 · 공연 1 · 등급 1 · 회원 1,000 · 예매 1,000 · 결제 1,000 (결제 id = 예매 id = 회원 id) */
    void seedPayments() {
        jdbc.update("INSERT INTO organizer (id, name, platform_fee_rate, created_at) VALUES (1, '기획사', 0.0500, NOW(6))");
        jdbc.update("""
                INSERT INTO event (id, organizer_id, title, venue, starts_at, sale_starts_at, sale_ends_at, status)
                VALUES (1, 1, '공연', '공연장', '2026-12-24 19:00', '2026-11-01', '2026-12-23', 'OPEN')""");
        jdbc.update("""
                INSERT INTO ticket_grade (id, event_id, name, price, total_quantity, remaining_quantity)
                VALUES (1, 1, 'R', 10000, 2000, 1000)""");
        String seq = """
                WITH d AS (SELECT 0 n UNION ALL SELECT 1 UNION ALL SELECT 2 UNION ALL SELECT 3 UNION ALL SELECT 4
                           UNION ALL SELECT 5 UNION ALL SELECT 6 UNION ALL SELECT 7 UNION ALL SELECT 8 UNION ALL SELECT 9)
                SELECT a.n * 100 + b.n * 10 + c.n + 1 AS id FROM d a, d b, d c""";
        jdbc.update("INSERT INTO member (id, email, name, created_at) "
                + seq.replace("AS id FROM", "AS id, CONCAT('m', a.n * 100 + b.n * 10 + c.n + 1, '@test.io'), 'm', NOW(6) FROM"));
        jdbc.update("""
                INSERT INTO reservation (id, event_id, ticket_grade_id, member_id, quantity, status, expires_at,
                                         idempotency_key, created_at)
                SELECT id, 1, 1, id, 1, 'CONFIRMED', '2026-11-30 23:00', CONCAT('t-', id), '2026-11-30 09:00'
                  FROM (%s) s""".formatted(seq));
        jdbc.update("""
                INSERT INTO payment (id, reservation_id, pg_tx_id, amount, status, approved_at, created_at)
                SELECT id, id, CONCAT('pg_20261130_', LPAD(id, 9, '0')), 10000 + id * 100, 'APPROVED',
                       TIMESTAMP('2026-11-30 10:00:00') + INTERVAL id SECOND, '2026-11-30 09:00'
                  FROM (%s) s""".formatted(seq));
        jdbc.update("UPDATE payment SET status = 'CANCELLED', cancelled_at = '2026-11-30 20:00' WHERE id BETWEEN 1 AND 5");
        jdbc.update("UPDATE payment SET status = 'CANCELLED', cancelled_at = '2026-12-01 09:00' WHERE id BETWEEN 6 AND 8");
        jdbc.update("UPDATE payment SET status = 'CANCELLED', cancelled_at = '2026-11-30 21:00' WHERE id = 14");
        jdbc.update("UPDATE payment SET status = 'FAILED', approved_at = NULL WHERE id = 15");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM payment", Long.class)).isEqualTo(PAYMENTS);
    }

    /** PG 거래 파일(docs/pg-file-format.md 2절 형식). skip에 든 결제의 승인 줄은 빼고 쓴다 */
    static void writePgFile(Set<Long> skip) throws IOException {
        StringBuilder out = new StringBuilder(PgFileLine.HEADER).append('\n');
        for (long id = 1; id <= PAYMENTS; id++) {
            if (id == 12 || skip.contains(id)) {
                continue;
            }
            long pgAmount = amount(id) + (id == 10 ? 100 : id == 11 ? -2_900 : 0);
            out.append(line(txId(id), "APPROVE", "", id, pgAmount, approvedAt(id)));
            if (id <= 5 || id == 13) {
                out.append(line(txId(id), "CANCEL", "pgc_20261130_%08d".formatted(id), id, pgAmount, D.atTime(22, 0)));
            }
        }
        out.append(line(phantom(1), "APPROVE", "", 900_000_000_001L, 50_000, D.atTime(11, 0)));
        out.append(line(phantom(2), "APPROVE", "", 900_000_000_002L, 77_000, D.atTime(12, 0)));
        Files.createDirectories(PG_DIR);
        Files.writeString(PG_DIR.resolve("pg-transactions-" + D + ".csv"), out, StandardCharsets.UTF_8);
    }

    static String line(String pgTxId, String type, String cancelTxId, long orderId, long amount, LocalDateTime at) {
        long fee = "APPROVE".equals(type) ? amount * 25 / 1000 : 0;
        return String.join(",", pgTxId, type, cancelTxId, String.valueOf(orderId), String.valueOf(amount),
                String.valueOf(fee), at.toString()) + "\n";
    }
}
