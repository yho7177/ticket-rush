package io.github.yho7177.ticketrush.settlement.settle;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.Collection;
import java.util.List;
import java.util.Map;

import io.github.yho7177.ticketrush.settlement.reconcile.PgFileLine;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.batch.core.BatchStatus;
import org.springframework.batch.core.job.Job;
import org.springframework.batch.core.job.JobExecution;
import org.springframework.batch.core.job.parameters.JobParametersBuilder;
import org.springframework.batch.core.step.StepExecution;
import org.springframework.batch.test.JobOperatorTestUtils;
import org.springframework.batch.test.JobRepositoryTestUtils;
import org.springframework.batch.test.context.SpringBatchTest;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.jdbc.core.JdbcTemplate;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.mysql.MySQLContainer;

/**
 * 결제 300건으로 nightlySettlementJob을 실제 MySQL에서 돌려 정산 Step의 결과를 본다.
 * <pre>
 * 기획사 = id % 3 + 1 (수수료율 5%, 7%, 12.34%), 금액 = 10,001 + id × 37원
 * 1~10   같은 날 환불(우리·PG 모두)   MATCHED → SALE 줄이 있어야 한다
 * 20     PG 금액이 100원 많음         AMOUNT_MISMATCH → 정산하지 않음
 * 21     PG 파일에 없음               MISSING_IN_PG   → 정산하지 않음
 * 나머지                              MATCHED
 * </pre>
 */
@SpringBatchTest
@SpringBootTest(properties = {
        "reconciliation.pg-files-dir=build/test-settle-pg-files",
        // 298건이 여러 페이지에 걸치고 마지막 페이지가 꽉 차지 않게 한다
        "settlement.chunk-size=50",
})
@Testcontainers(disabledWithoutDocker = true)
class SettlementStepsTest {

    @Container
    @ServiceConnection
    static MySQLContainer mysql = new MySQLContainer("mysql:8.4")
            .withUrlParam("rewriteBatchedStatements", "true");

    static final LocalDate D = LocalDate.of(2026, 11, 30);
    static final int PAYMENTS = 300;
    static final long MATCHED = 298;

    @Autowired
    JobOperatorTestUtils jobs;
    @Autowired
    JobRepositoryTestUtils jobRepositoryTestUtils;
    @Autowired
    JdbcTemplate jdbc;

    @BeforeEach
    void setUp(@Autowired @Qualifier("nightlySettlementJob") Job job) throws IOException {
        jobs.setJob(job);
        jobRepositoryTestUtils.removeJobExecutions();
        for (String table : List.of("settlement_detail", "reconciliation_result", "pg_transaction")) {
            jdbc.execute("TRUNCATE TABLE " + table);
        }
        if (jdbc.queryForObject("SELECT COUNT(*) FROM payment", Long.class) == 0) {
            seed();
        }
        writePgFile();
    }

    @Test
    void MATCHED_거래만_SALE_줄이_되고_금액이_손계산과_같다() throws Exception {
        StepExecution step = run().stream().filter(s -> s.getStepName().equals("saleDetailStep")).findFirst().orElseThrow();
        assertThat(step.getReadCount()).isEqualTo(MATCHED);
        assertThat(step.getWriteCount()).isEqualTo(MATCHED);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM settlement_detail WHERE settle_date = ? AND line_type = 'SALE'",
                Long.class, D)).isEqualTo(MATCHED);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM settlement_detail WHERE payment_id IN (20, 21)", Long.class))
                .isZero();
        // 같은 날 환불된 결제도 SALE 줄은 남는다(ADR 0026)
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM settlement_detail WHERE payment_id BETWEEN 1 AND 10", Long.class))
                .isEqualTo(10);

        assertThat(line(30)).isEqualTo(List.of(1L, 11_111L, 555L, 277L, 10_279L));    // 5%     = 555.55
        assertThat(line(31)).isEqualTo(List.of(2L, 11_148L, 780L, 278L, 10_090L));    // 7%     = 780.36
        assertThat(line(32)).isEqualTo(List.of(3L, 11_185L, 1_380L, 279L, 9_526L));   // 12.34% = 1,380.229

        // 배치 코드를 거치지 않고 SQL로 다시 계산한 값과 다른 줄이 없다
        assertThat(jdbc.queryForObject("""
                SELECT COUNT(*)
                  FROM settlement_detail d
                  JOIN payment p ON p.id = d.payment_id
                  JOIN reservation v ON v.id = p.reservation_id
                  JOIN event e ON e.id = v.event_id
                  JOIN organizer o ON o.id = e.organizer_id
                  JOIN pg_transaction t ON t.settle_date = d.settle_date AND t.pg_tx_id = p.pg_tx_id AND t.tx_type = 'APPROVE'
                 WHERE d.organizer_id <> o.id OR d.pg_tx_id <> p.pg_tx_id OR d.gross_amount <> p.amount
                    OR d.platform_fee <> FLOOR(p.amount * o.platform_fee_rate) OR d.pg_fee <> t.pg_fee
                    OR d.net_amount <> d.gross_amount - d.platform_fee - d.pg_fee""", Long.class)).isZero();
    }

    @Test
    void 같은_날짜를_다시_돌려도_줄이_늘거나_바뀌지_않는다() throws Exception {
        run();
        Map<String, Object> first = fingerprint();

        jobRepositoryTestUtils.removeJobExecutions();
        run();

        assertThat(fingerprint()).isEqualTo(first);
        assertThat(first.get("line_count")).isEqualTo(MATCHED);
    }

    @Test
    void 다른_날짜에_이미_정산된_거래의_줄은_덮어쓰지_않는다() throws Exception {
        jdbc.update("""
                INSERT INTO settlement_detail (settle_date, pg_tx_id, organizer_id, payment_id, line_type,
                                               gross_amount, platform_fee, pg_fee, net_amount)
                VALUES ('2026-11-29', ?, 1, 40, 'SALE', 1000, 50, 25, 925)""", txId(40));

        run();

        assertThat(line(40)).isEqualTo(List.of(1L, 1_000L, 50L, 25L, 925L));
        assertThat(jdbc.queryForObject("SELECT settle_date FROM settlement_detail WHERE payment_id = 40", LocalDate.class))
                .isEqualTo(LocalDate.of(2026, 11, 29));
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM settlement_detail WHERE settle_date = ?", Long.class, D))
                .isEqualTo(MATCHED - 1);
    }

    // ---------------------------------------------------------------- 도우미

    /** @SpringBatchTest는 JobExecution·StepExecution을 돌려주는 메서드를 테스트마다 스스로 부른다. 그래서 목록으로 돌려준다 */
    Collection<StepExecution> run() throws Exception {
        JobExecution execution = jobs.startJob(
                new JobParametersBuilder().addString("targetDate", D.toString()).toJobParameters());
        assertThat(execution.getStatus()).isEqualTo(BatchStatus.COMPLETED);
        return execution.getStepExecutions();
    }

    /** 기획사, gross, 플랫폼 수수료, PG 수수료, net */
    List<Long> line(long paymentId) {
        return jdbc.queryForObject("""
                SELECT organizer_id, gross_amount, platform_fee, pg_fee, net_amount
                  FROM settlement_detail WHERE payment_id = ? AND line_type = 'SALE'""",
                (rs, i) -> List.of(rs.getLong(1), rs.getLong(2), rs.getLong(3), rs.getLong(4), rs.getLong(5)), paymentId);
    }

    Map<String, Object> fingerprint() {
        return jdbc.queryForMap("""
                SELECT COUNT(*) AS line_count, SUM(net_amount) AS net_sum,
                       BIT_XOR(CRC32(CONCAT_WS('|', settle_date, pg_tx_id, organizer_id, payment_id, line_type,
                               gross_amount, platform_fee, pg_fee, net_amount))) AS checksum
                  FROM settlement_detail""");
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
                       IF(id <= 10, 'CANCELLED', 'APPROVED'), '2026-11-30 10:00',
                       IF(id <= 10, '2026-11-30 20:00', NULL), '2026-11-30 09:00'
                  FROM s""".formatted(ids));
    }

    static void writePgFile() throws IOException {
        StringBuilder out = new StringBuilder(PgFileLine.HEADER).append('\n');
        for (long id = 1; id <= PAYMENTS; id++) {
            if (id == 21) {
                continue;
            }
            long pgAmount = amount(id) + (id == 20 ? 100 : 0);
            out.append("%s,APPROVE,,%d,%d,%d,2026-11-30T10:00\n".formatted(txId(id), id, pgAmount, pgAmount * 25 / 1000));
            if (id <= 10) {
                out.append("%s,CANCEL,pgc_%d,%d,%d,0,2026-11-30T20:00\n".formatted(txId(id), id, id, pgAmount));
            }
        }
        Path dir = Path.of("build/test-settle-pg-files");
        Files.createDirectories(dir);
        Files.writeString(dir.resolve("pg-transactions-" + D + ".csv"), out);
    }
}
