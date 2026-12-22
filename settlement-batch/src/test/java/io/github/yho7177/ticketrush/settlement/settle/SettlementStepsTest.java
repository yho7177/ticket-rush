package io.github.yho7177.ticketrush.settlement.settle;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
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
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;
import java.util.stream.LongStream;

import io.github.yho7177.ticketrush.settlement.reconcile.PgFileLine;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.batch.core.BatchStatus;
import org.springframework.batch.core.job.Job;
import org.springframework.batch.core.job.JobExecution;
import org.springframework.batch.core.job.parameters.JobParametersBuilder;
import org.springframework.batch.core.scope.context.StepSynchronizationManager;
import org.springframework.batch.core.step.StepExecution;
import org.springframework.batch.infrastructure.item.Chunk;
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
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.mysql.MySQLContainer;

/**
 * 결제 300건으로 nightlySettlementJob을 실제 MySQL에서 돌려 정산 Step의 결과를 본다.
 * <pre>
 * 기획사 = id % 3 + 1 (수수료율 5%, 7%, 12.34%), 금액 = 10,001 + id × 37원
 * 1~10   같은 날 환불(우리·PG 모두)   MATCHED → SALE 줄과 REFUND 줄
 * 11~13  다음 날 환불(우리·PG 모두)   MATCHED → 다음 날 정산에 REFUND 줄
 * 14     다음 날 PG 취소 줄만 있음     MATCHED → 차감하지 않음
 * 15     다음 날 우리 환불만 있음      MATCHED → 차감하지 않음
 * 20     PG 금액이 100원 많음         AMOUNT_MISMATCH → 정산하지 않음(다음 날 환불도 차감하지 않음)
 * 21     PG 파일에 없음               MISSING_IN_PG   → 정산하지 않음
 * 나머지                              MATCHED
 * </pre>
 */
@SpringBatchTest
@SpringBootTest(properties = {
        "reconciliation.pg-files-dir=build/test-settle-pg-files",
        // 298건 = 파티션 8개 × 37~38건, 파티션마다 6청크이고 마지막 청크는 꽉 차지 않는다
        "settlement.chunk-size=7",
})
@AutoConfigureMockMvc
@Testcontainers(disabledWithoutDocker = true)
class SettlementStepsTest {

    @Container
    @ServiceConnection
    static MySQLContainer mysql = new MySQLContainer("mysql:8.4")
            .withUrlParam("rewriteBatchedStatements", "true");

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
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM settlement_detail WHERE payment_id BETWEEN 1 AND 10 AND line_type = 'SALE'", Long.class))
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
                 WHERE d.line_type = 'SALE'
                   AND (d.organizer_id <> o.id OR d.pg_tx_id <> p.pg_tx_id OR d.gross_amount <> p.amount
                    OR d.platform_fee <> FLOOR(p.amount * o.platform_fee_rate) OR d.pg_fee <> t.pg_fee
                    OR d.net_amount <> d.gross_amount - d.platform_fee - d.pg_fee)""", Long.class)).isZero();
    }

    @Test
    void 같은_날짜를_다시_돌려도_줄이_늘거나_바뀌지_않는다() throws Exception {
        run();
        Map<String, Object> first = fingerprint();

        jobRepositoryTestUtils.removeJobExecutions();
        run();

        assertThat(fingerprint()).isEqualTo(first);
        assertThat(first.get("line_count")).isEqualTo(MATCHED + SAME_DAY_REFUNDS);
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
                .isEqualTo(MATCHED - 1 + SAME_DAY_REFUNDS);
    }

    @Test
    void 같은_날_환불된_결제는_SALE_줄과_REFUND_줄이_둘_다_남고_합이_0이다() throws Exception {
        run();

        assertThat(refundedPayments(D)).containsExactly(1L, 2L, 3L, 4L, 5L, 6L, 7L, 8L, 9L, 10L);
        assertThat(jdbc.queryForObject("""
                SELECT COUNT(*) FROM (
                    SELECT payment_id FROM settlement_detail WHERE payment_id BETWEEN 1 AND 10 GROUP BY payment_id
                    HAVING COUNT(*) = 2 AND SUM(gross_amount) = 0 AND SUM(platform_fee) = 0
                       AND SUM(pg_fee) = 0 AND SUM(net_amount) = 0) t""", Long.class)).isEqualTo(10);
    }

    @Test
    void 다음_날_환불은_환불된_날에_SALE_줄을_뒤집어_남기고_지난_정산은_그대로다() throws Exception {
        run();
        Map<String, Object> saleDay = fingerprint();
        // 판매 뒤 수수료율이 바뀌어도 환불은 SALE 줄 값을 쓴다
        jdbc.update("UPDATE organizer SET platform_fee_rate = 0.2000");
        try {
            run(NEXT, BatchStatus.COMPLETED);
        } finally {
            jdbc.update("UPDATE organizer SET platform_fee_rate = ELT(id, 0.0500, 0.0700, 0.1234)");
        }

        // 14(우리 기록 없음), 15(PG 취소 줄 없음), 20(SALE 줄 없음)은 차감하지 않는다
        assertThat(refundedPayments(NEXT)).containsExactly(11L, 12L, 13L);
        // 기획사 3(12.34%), 10,408원: 수수료 1,284.3472 → 1,284원
        assertThat(line(11, "SALE")).isEqualTo(List.of(3L, 10_408L, 1_284L, 260L, 8_864L));
        assertThat(line(11, "REFUND")).isEqualTo(List.of(3L, -10_408L, -1_284L, -260L, -8_864L));
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM settlement_detail WHERE settle_date = ?", Long.class, NEXT))
                .isEqualTo(3);

        jdbc.update("DELETE FROM settlement_detail WHERE settle_date = ?", NEXT);
        assertThat(fingerprint()).isEqualTo(saleDay);
    }

    @Test
    void 기획사별_합계가_결제에서_바로_계산한_값과_같고_API로_조회된다() throws Exception {
        run();

        long[] rates = {500, 700, 1_234};
        for (int organizer = 1; organizer <= 3; organizer++) {
            long sales = 0, refunds = 0, platformFee = 0, pgFee = 0;
            for (long id = 1; id <= PAYMENTS; id++) {
                if (id % 3 + 1 != organizer || id == 20 || id == 21) {
                    continue;
                }
                sales += amount(id);
                if (id <= 10) {
                    refunds += amount(id);   // 같은 날 환불은 수수료까지 0이 된다
                } else {
                    platformFee += amount(id) * rates[organizer - 1] / 10_000;
                    pgFee += amount(id) * 25 / 1_000;
                }
            }
            assertThat(settlement(D, organizer)).as("기획사 " + organizer).containsExactly(
                    sales, refunds, platformFee, pgFee, sales - refunds - platformFee - pgFee, "CALCULATED");
        }

        long payout = jdbc.queryForObject("SELECT SUM(net_amount) FROM settlement_detail", Long.class);
        mvc.perform(get("/api/admin/settlements").param("date", D.toString()).param("size", "2"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.job.status").value("COMPLETED"))
                .andExpect(jsonPath("$.totals.organizers").value(3))
                .andExpect(jsonPath("$.totals.payoutAmount").value(payout))
                .andExpect(jsonPath("$.items.length()").value(2))
                .andExpect(jsonPath("$.items[0].organizerName").value("A"))
                .andExpect(jsonPath("$.items[0].status").value("CALCULATED"))
                .andExpect(jsonPath("$.nextAfterOrganizerId").value(2));
        mvc.perform(get("/api/admin/settlements").param("date", D.toString()).param("size", "2").param("afterOrganizerId", "2"))
                .andExpect(jsonPath("$.items.length()").value(1))
                .andExpect(jsonPath("$.items[0].organizerId").value(3))
                .andExpect(jsonPath("$.nextAfterOrganizerId").doesNotExist());
        mvc.perform(get("/api/admin/settlements").param("date", "2026-01-01"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.totals.organizers").value(0))
                .andExpect(jsonPath("$.items.length()").value(0));
    }

    @Test
    void 환불만_있는_날의_지급액은_음수로_저장된다() throws Exception {
        run();
        run(NEXT, BatchStatus.COMPLETED);

        assertThat(settlement(NEXT, 3)).containsExactly(0L, 10_408L, -1_284L, -260L, -8_864L, "CALCULATED");
    }

    @Test
    void 확정되거나_지급된_정산은_다시_돌려도_그대로다() throws Exception {
        run();
        jdbc.update("UPDATE settlement SET status = 'CONFIRMED' WHERE organizer_id = 1");
        jdbc.update("UPDATE settlement SET status = 'PAID' WHERE organizer_id = 2");
        List<Map<String, Object>> locked = jdbc.queryForList("SELECT * FROM settlement WHERE organizer_id IN (1, 2) ORDER BY id");
        List<Object> calculated = settlement(D, 3);

        // 수수료율이 바뀐 채 강제로 다시 돌린다. 보호가 없으면 세 행 모두 값이 달라진다
        jdbc.update("UPDATE organizer SET platform_fee_rate = 0.2000");
        jobRepositoryTestUtils.removeJobExecutions();
        try {
            run();
        } finally {
            jdbc.update("UPDATE organizer SET platform_fee_rate = ELT(id, 0.0500, 0.0700, 0.1234)");
        }

        assertThat(jdbc.queryForList("SELECT * FROM settlement WHERE organizer_id IN (1, 2) ORDER BY id")).isEqualTo(locked);
        assertThat(settlement(D, 3)).isNotEqualTo(calculated);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM settlement", Long.class)).isEqualTo(3);
    }

    @Test
    void 데이터_오류_거래만_건너뛰고_기록한다() throws Exception {
        writePgFile(Set.of(50L));   // PG 수수료가 결제금액보다 크다

        run();

        assertThat(skips()).containsExactly("saleDetailWorker " + txId(50) + " PROCESS SettlementDataException");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM settlement_detail WHERE payment_id = 50", Long.class)).isZero();
        assertThat(fingerprint().get("line_count")).isEqualTo(MATCHED - 1 + SAME_DAY_REFUNDS);
    }

    @Test
    void 쓰기에서_데이터_오류가_나면_같은_청크의_나머지는_저장된다() throws Exception {
        doAnswer(call -> {
            Chunk<SettlementLine> chunk = call.getArgument(0);
            if (chunk.getItems().stream().anyMatch(line -> line.paymentId() == 77)) {
                throw new DataIntegrityViolationException("일부러 낸 제약 위반");
            }
            return call.callRealMethod();
        }).when(settlementLineWriter).write(any());

        run();

        assertThat(skips()).containsExactly("saleDetailWorker " + txId(77) + " WRITE DataIntegrityViolationException");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM settlement_detail WHERE payment_id = 77", Long.class)).isZero();
        assertThat(fingerprint().get("line_count")).isEqualTo(MATCHED - 1 + SAME_DAY_REFUNDS);
    }

    @Test
    void skip은_파티션을_합쳐_100건까지_되고_101건이면_Job이_실패한다() throws Exception {
        writePgFile(LongStream.rangeClosed(101, 200).boxed().collect(Collectors.toSet()));
        run();
        assertThat(skips()).hasSize(100);
        assertThat(fingerprint().get("line_count")).isEqualTo(MATCHED - 100 + SAME_DAY_REFUNDS);

        clear();
        writePgFile(LongStream.rangeClosed(101, 201).boxed().collect(Collectors.toSet()));
        run(D, BatchStatus.FAILED);
        assertThat(skips()).hasSize(100);

        // 재시작해도 이미 기록된 거래를 새로 세지 않고, 101번째에서 다시 실패한다
        run(D, BatchStatus.FAILED);
        assertThat(skips()).hasSize(100);
    }

    @Test
    void 일시_오류는_3번까지_다시_하고_결과가_같다() throws Exception {
        run();
        Map<String, Object> expected = fingerprint();

        clear();
        AtomicInteger failures = deadlocksInP2(3);
        run();
        assertThat(failures).hasValue(3);
        assertThat(fingerprint()).isEqualTo(expected);
        assertThat(skips()).isEmpty();

        clear();
        deadlocksInP2(4);
        Collection<StepExecution> failed = run(D, BatchStatus.FAILED);
        assertThat(failed).filteredOn(s -> s.getStepName().equals("saleDetailWorker:p2"))
                .allSatisfy(s -> assertThat(s.getStatus()).isEqualTo(BatchStatus.FAILED));
        assertThat(skips()).isEmpty();
    }

    @Test
    void 리포트는_판매와_환불이_어떻게_됐는지_남김없이_센다() throws Exception {
        run();
        assertThat(report()).isEqualTo(Map.of(
                ReportItem.MATCHED, 298L, ReportItem.MISMATCH, 2L, ReportItem.SALE, 298L, ReportItem.REFUND, 10L));

        run(NEXT, BatchStatus.COMPLETED);
        // 14 PG에만, 15 우리에만, 20 판매가 금액 불일치. 셋 다 차감되지 않았다
        assertThat(report()).isEqualTo(Map.of(ReportItem.REFUND, 3L, ReportItem.REFUND_PG_ONLY, 1L,
                ReportItem.REFUND_OURS_ONLY, 1L, ReportItem.REFUND_SALE_EXCLUDED, 1L));

        for (String step : List.of("pgFileLoadStep", "saleDetailStep", "refundDetailStep", "summaryStep", "job")) {
            assertThat(registry.get("settlement.step.duration").tag("step", step).gauge().value()).as(step).isPositive();
        }
    }

    @Test
    void 앞_날짜_정산이_끝나지_않았으면_빠진_환불을_리포트에_센다() throws Exception {
        run(NEXT, BatchStatus.COMPLETED);

        assertThat(refundedPayments(NEXT)).isEmpty();
        // 11~13과 20. 앞 날짜 대사가 없어 20이 불일치인지도 아직 모른다
        assertThat(report()).isEqualTo(Map.of(ReportItem.REFUND_WAITING_SALE, 4L, ReportItem.REFUND_PG_ONLY, 1L,
                ReportItem.REFUND_OURS_ONLY, 1L));
    }

    @Test
    void 리포트는_빠진_줄과_남은_줄과_어긋난_합계를_찾는다() throws Exception {
        writePgFile(Set.of(50L));
        run();
        jdbc.update("DELETE FROM settlement_detail WHERE payment_id = 1 AND line_type = 'REFUND'");
        jdbc.update("DELETE FROM settlement_detail WHERE payment_id = 60");
        jdbc.update("UPDATE settlement_detail SET settle_date = '2026-11-29' WHERE payment_id = 70");
        jdbc.update("UPDATE reconciliation_result SET result_type = 'STATUS_MISMATCH' WHERE payment_id = 80");
        jdbc.update("UPDATE settlement SET pg_fee = pg_fee + 1, status = 'CONFIRMED' WHERE organizer_id = 3");

        Map<ReportItem, Long> counts = reporter.count(D);

        assertThat(counts).containsAllEntriesOf(Map.of(ReportItem.SKIPPED, 1L, ReportItem.REFUND_MISSING, 1L,
                ReportItem.SALE_MISSING, 1L, ReportItem.OTHER_DATE, 1L, ReportItem.STALE_LINE, 1L));
        // 1과 70은 기획사 2, 60은 기획사 1, 직접 고친 합계는 기획사 3
        assertThat(counts).containsEntry(ReportItem.ORGANIZER_DIFF, 3L);
    }

    @Test
    void 처리_건수_지표는_Step마다_쓴_건수만큼_는다() throws Exception {
        Map<String, Double> before = stepItems();
        run();
        Map<String, Double> after = stepItems();

        after.replaceAll((step, n) -> n - before.get(step));
        // 적재 = 승인 299줄 + 취소 10줄, 우리 기준 대사 = PG 파일에 없는 21번 하나
        assertThat(after).isEqualTo(Map.of("pgFileLoadStep", 309.0, "pgSideReconcileStep", 299.0,
                "ourSideReconcileStep", 1.0, "saleDetailStep", 298.0, "refundDetailStep", 10.0));
    }

    @Test
    void 검산_SQL은_원본에서_다시_계산한_값과_비교하고_1원만_달라도_찾는다() throws Exception {
        writePgFile(Set.of(50L));   // 건너뛴 거래가 있어도 통과한다
        run();
        run(NEXT, BatchStatus.COMPLETED);
        assertThat(settlementCheck(D)).hasSize(7).allSatisfy(row -> assertThat(row).endsWith("SAME"));
        assertThat(settlementCheck(NEXT)).hasSize(7).allSatisfy(row -> assertThat(row).endsWith("SAME"));

        jdbc.update("UPDATE settlement_detail SET platform_fee = platform_fee + 1, net_amount = net_amount - 1 WHERE payment_id = 30");
        jdbc.update("DELETE FROM settlement_detail WHERE payment_id = 5 AND line_type = 'REFUND'");
        jdbc.update("UPDATE settlement SET payout_amount = payout_amount - 1 WHERE settle_date = ? AND organizer_id = 1", D);
        assertThat(settlementCheck(D)).filteredOn(row -> row.endsWith("DIFF")).extracting(row -> row.split(":")[0])
                .containsExactly("REFUND line count", "SALE lines not identical", "REFUND lines not identical",
                        "organizers not identical", "payout sum");
    }

    @Test
    void 환불_금액이_판매_금액과_다르면_데이터_오류다() {
        assertThatThrownBy(() -> SettlementLine.refund(new RefundRow("pg_1", 1, 1, 9_000, 10_000, 10_000, 500, 250, 9_250), D))
                .isInstanceOf(SettlementDataException.class).hasMessageContaining("9000");
        assertThatThrownBy(() -> SettlementLine.refund(new RefundRow("pg_1", 1, 1, 10_000, 9_000, 10_000, 500, 250, 9_250), D))
                .isInstanceOf(SettlementDataException.class);
    }

    @Test
    void 파티션_8개가_거래를_겹치지_않게_나눠_읽는다() throws Exception {
        Map<String, Long> reads = workers(run());

        assertThat(reads).containsExactlyInAnyOrderEntriesOf(Map.of("p0", 37L, "p1", 37L, "p2", 37L, "p3", 38L,
                "p4", 37L, "p5", 37L, "p6", 37L, "p7", 38L));
    }

    @Test
    void p3가_3번째_청크_뒤에_죽으면_재시작은_p3만_4번째_청크부터_이어_하고_결과가_같다() throws Exception {
        run();
        Map<String, Object> uninterrupted = fingerprint();
        List<String> p3 = jdbc.queryForList("""
                SELECT pg_tx_id FROM reconciliation_result WHERE settle_date = ? AND result_type = 'MATCHED'
                 ORDER BY pg_tx_id LIMIT 38 OFFSET 111""", String.class, D);
        jobRepositoryTestUtils.removeJobExecutions();
        jdbc.execute("TRUNCATE TABLE settlement_detail");

        // 4번째 청크의 INSERT까지 끝난 뒤 커밋 전에 죽는다
        AtomicInteger p3Chunks = new AtomicInteger();
        doAnswer(call -> {
            Object result = call.callRealMethod();
            if (partition().equals("p3") && p3Chunks.incrementAndGet() == 4) {
                throw new IllegalStateException("p3 강제 종료");
            }
            return result;
        }).when(settlementLineWriter).write(any());

        Collection<StepExecution> failed = run(D, BatchStatus.FAILED);

        assertThat(failed).filteredOn(s -> s.getStepName().startsWith("saleDetailWorker:"))
                .hasSize(8)
                .allSatisfy(s -> assertThat(s.getStatus()).as(s.getStepName()).isEqualTo(
                        s.getStepName().endsWith(":p3") ? BatchStatus.FAILED : BatchStatus.COMPLETED));
        // p3는 3청크(21건)만 커밋됐고, 4번째 청크의 7건은 롤백됐다
        assertThat(savedIn(p3)).containsExactlyElementsOf(p3.subList(0, 21));
        assertThat(fingerprint().get("line_count")).isEqualTo(MATCHED - 17);

        // 재시작: 어느 파티션이 어떤 거래를 썼는지 모두 기록한다
        Map<String, List<String>> written = new ConcurrentHashMap<>();
        doAnswer(call -> {
            Chunk<SettlementLine> chunk = call.getArgument(0);
            chunk.forEach(line -> written.computeIfAbsent(partition(), k -> new CopyOnWriteArrayList<>()).add(line.pgTxId()));
            return call.callRealMethod();
        }).when(settlementLineWriter).write(any());

        Collection<StepExecution> restarted = run();

        assertThat(workers(restarted)).isEqualTo(Map.of("p3", 17L));
        // saleDetailStep이 실패해 못 돌았던 환불 Step도 이번에 돈다
        assertThat(written).isEqualTo(Map.of("p3", p3.subList(21, 38),
                "refundDetailStep", LongStream.rangeClosed(1, 10).mapToObj(SettlementStepsTest::txId).toList()));
        // 대사 Step은 정산과 달리 처음부터 다시 돌았다
        assertThat(restarted).extracting(StepExecution::getStepName).contains("pgFileLoadStep", "ourSideReconcileStep");
        assertThat(fingerprint()).isEqualTo(uninterrupted);
    }

    // ---------------------------------------------------------------- 도우미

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

    /** data-gen/settlement-check.sql을 그대로 돌린다. "항목: 기대 실제 SAME|DIFF" */
    List<String> settlementCheck(LocalDate date) throws IOException {
        String sql = Files.readString(Path.of("../data-gen/settlement-check.sql")).strip().replaceFirst(";$", "");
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
                       IF(id <= 15 OR id = 20, 'CANCELLED', 'APPROVED'), '2026-11-30 10:00',
                       CASE WHEN id <= 10 THEN '2026-11-30 20:00' WHEN id <= 15 OR id = 20 THEN '2026-12-01 09:00' END, '2026-11-30 09:00'
                  FROM s""".formatted(ids));
        jdbc.update("""
                INSERT INTO refund (payment_id, amount, pg_refund_tx_id, reason, refunded_at)
                SELECT id, amount, CONCAT('pgc_', id), '테스트', cancelled_at FROM payment
                 WHERE cancelled_at IS NOT NULL AND id <> 14""");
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
        Path dir = Path.of("build/test-settle-pg-files");
        Files.createDirectories(dir);
        Files.writeString(dir.resolve("pg-transactions-" + D + ".csv"), out);
        // 다음 날 파일에는 지난 결제의 취소 줄만 있다
        StringBuilder next = new StringBuilder(PgFileLine.HEADER).append('\n');
        for (long id : new long[] {11, 12, 13, 14, 20}) {
            next.append("%s,CANCEL,pgc_%d,%d,%d,0,2026-12-01T09:00\n".formatted(txId(id), id, id, amount(id)));
        }
        Files.writeString(dir.resolve("pg-transactions-" + NEXT + ".csv"), next);
    }
}
