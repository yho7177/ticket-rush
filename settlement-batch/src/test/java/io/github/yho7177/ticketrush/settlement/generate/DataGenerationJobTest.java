package io.github.yho7177.ticketrush.settlement.generate;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.springframework.batch.core.BatchStatus;
import org.springframework.batch.core.job.Job;
import org.springframework.batch.core.job.JobExecution;
import org.springframework.batch.core.job.parameters.JobParametersBuilder;
import org.springframework.batch.core.launch.JobOperator;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.jdbc.core.JdbcTemplate;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.mysql.MySQLContainer;

/**
 * 작은 규모로 dataGenerationJob 전체를 실제 MySQL에서 두 번 돌려, 결과 지문(data-gen/fingerprint.sql)이 같은지 본다.
 */
@SpringBootTest(properties = {
        "generation.organizers=20",
        "generation.events=50",
        "generation.members=5003",
        "generation.chunk-size=500",
        "generation.export-dir=build/test-exports",
        // generate 프로필과 같게: 작업의 연결에서 FK 검사를 끈다
        "spring.datasource.hikari.connection-init-sql=SET foreign_key_checks = 0",
})
@Testcontainers(disabledWithoutDocker = true)
class DataGenerationJobTest {

    @Container
    @ServiceConnection
    static MySQLContainer mysql = new MySQLContainer("mysql:8.4")
            .withUrlParam("rewriteBatchedStatements", "true");

    @Autowired
    JobOperator jobOperator;
    @Autowired
    Job dataGenerationJob;
    @Autowired
    JdbcTemplate jdbc;

    private static final String FINGERPRINT;

    static {
        try {
            FINGERPRINT = Files.readString(Path.of("../data-gen/fingerprint.sql"));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    @Test
    void 같은_시드로_두_번_만들면_모든_행이_같다() throws Exception {
        List<Map<String, Object>> first = run("first");
        long exportLines = Files.lines(Path.of("build/test-exports/approved-payments-2026-11-30.csv")).count();

        truncate();
        List<Map<String, Object>> second = run("second");

        assertThat(second).isEqualTo(first);
        assertThat(row(first, "reservation").get("row_count")).isEqualTo(3_000L);
        assertThat(row(first, "payment").get("row_count")).isEqualTo(3_000L);
        assertThat(row(first, "ticket_grade").get("row_count")).isEqualTo(150L);
        assertThat(row(first, "member").get("row_count")).isEqualTo(5_003L);
        long refunds = (Long) row(first, "refund").get("row_count");
        assertThat(refunds).isBetween(50L, 140L);
        // 모든 결제가 그날 승인됐다 → 헤더 + 3,000줄
        assertThat(exportLines).isEqualTo(3_001L);

        // 판매 중 예매 수량과 재고가 맞고, 판매 중인 예매에서 같은 공연·같은 회원은 없다
        assertThat(jdbc.queryForObject("""
                SELECT SUM(total_quantity - remaining_quantity) FROM ticket_grade""", Long.class))
                .isEqualTo(jdbc.queryForObject("SELECT SUM(quantity) FROM reservation WHERE status = 'CONFIRMED'", Long.class));
        assertThat(jdbc.queryForObject("""
                SELECT COUNT(*) FROM payment p JOIN refund r ON r.payment_id = p.id
                 WHERE p.status <> 'CANCELLED' OR r.amount <> p.amount""", Long.class)).isZero();

        assertThat(differentSeed()).isNotEqualTo(first);
    }

    @Test
    void 고아_행이_있으면_검사_SQL이_찾는다() throws Exception {
        truncate();
        run("orphan");
        String check = new String(getClass().getResourceAsStream("/generate/orphan-check.sql").readAllBytes());
        assertThat(jdbc.queryForMap(check).values()).allMatch(n -> ((Number) n).longValue() == 0);

        // 연결이 FK 검사를 끈 상태라 없는 회원·결제를 가리키는 행도 들어간다
        jdbc.update("UPDATE reservation SET member_id = 99999999 WHERE id = 1");
        jdbc.update("INSERT INTO refund (payment_id, amount, pg_refund_tx_id, reason, refunded_at) VALUES (99999999, 1, 'x', 'x', NOW())");

        Map<String, Object> found = jdbc.queryForMap(check);
        assertThat(found.get("reservation_member")).isEqualTo(1L);
        assertThat(found.get("refund_payment")).isEqualTo(1L);
        assertThat(found.get("payment_reservation")).isEqualTo(0L);
    }

    private List<Map<String, Object>> differentSeed() throws Exception {
        truncate();
        return run("other", "7");
    }

    private List<Map<String, Object>> run(String attempt) throws Exception {
        return run(attempt, "42");
    }

    private List<Map<String, Object>> run(String attempt, String seed) throws Exception {
        JobExecution execution = jobOperator.start(dataGenerationJob, new JobParametersBuilder()
                .addString("date", "2026-11-30")
                .addString("seed", seed)
                .addString("count", "3000")
                .addString("attempt", attempt)
                .toJobParameters());
        assertThat(execution.getStatus()).isEqualTo(BatchStatus.COMPLETED);
        return jdbc.queryForList(FINGERPRINT);
    }

    private static Map<String, Object> row(List<Map<String, Object>> rows, String table) {
        return rows.stream().filter(r -> r.get("table_name").equals(table)).findFirst().orElseThrow();
    }

    private void truncate() {
        // 연결은 이미 FK 검사가 꺼져 있다(connection-init-sql). 다시 켜면 풀의 그 연결만 켜진 채로 남는다
        for (String t : new String[] {"refund", "payment", "reservation", "member", "ticket_grade", "event", "organizer"}) {
            jdbc.execute("TRUNCATE TABLE " + t);
        }
    }
}
