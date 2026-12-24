package io.github.yho7177.ticketrush.settlement.settle;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.nio.file.Files;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Set;

import io.github.yho7177.ticketrush.settlement.reconcile.PgFileLine;
import org.junit.jupiter.api.Test;
import org.springframework.batch.core.BatchStatus;
import org.springframework.batch.core.step.StepExecution;
import org.testcontainers.junit.jupiter.EnabledIfDockerAvailable;

/**
 * 정산 Step과 리포트의 결과. 데이터는 {@link SettlementTestBase}, 장애·재시작은 {@link SettlementFaultTest}.
 */
@EnabledIfDockerAvailable
class SettlementStepsTest extends SettlementTestBase {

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

        // 14(우리는 승인 상태), 15(PG 취소 줄 없음), 20(SALE 줄 없음)은 차감하지 않는다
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
        lock(1, "CONFIRMED");
        lock(2, "PAID");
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
        jdbc.update("UPDATE settlement SET pg_fee = pg_fee + 1 WHERE organizer_id = 3");
        lock(3, "CONFIRMED");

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

    /** 10만 원 3건: 정상, 환불, 만료와 승인이 겹쳐 자동 취소(refund 기록 없음). 정상 1건만 지급해야 한다 */
    @Test
    void 만료와_승인이_겹쳐_자동_취소된_결제는_지급액에_남지_않는다() throws Exception {
        LocalDate day = LocalDate.of(2026, 12, 5);
        try {
            jdbc.update("INSERT INTO organizer (id, name, platform_fee_rate, created_at) VALUES (4, 'D', 0.0500, NOW(6))");
            jdbc.update("""
                    INSERT INTO event (id, organizer_id, title, venue, starts_at, sale_starts_at, sale_ends_at, status)
                    VALUES (4, 4, '공연', '공연장', '2026-12-24 19:00', '2026-11-01', '2026-12-23', 'OPEN')""");
            jdbc.update("""
                    INSERT INTO ticket_grade (id, event_id, name, price, total_quantity, remaining_quantity)
                    VALUES (4, 4, 'R', 100000, 10, 9)""");
            jdbc.update("""
                    INSERT INTO reservation (id, event_id, ticket_grade_id, member_id, quantity, status, expires_at,
                                             idempotency_key, created_at)
                    VALUES (901, 4, 4, 1, 1, 'CONFIRMED', '2026-12-05 10:10', 't-901', '2026-12-05 10:00'),
                           (902, 4, 4, 2, 1, 'CANCELLED', '2026-12-05 10:10', 't-902', '2026-12-05 10:00'),
                           (903, 4, 4, 3, 1, 'EXPIRED',   '2026-12-05 10:10', 't-903', '2026-12-05 10:00')""");
            jdbc.update("""
                    INSERT INTO payment (id, reservation_id, pg_tx_id, amount, status, approved_at, cancelled_at, created_at)
                    VALUES (901, 901, 'pg_901', 100000, 'APPROVED',  '2026-12-05 10:10', NULL, '2026-12-05 10:09'),
                           (902, 902, 'pg_902', 100000, 'CANCELLED', '2026-12-05 10:10', '2026-12-05 11:00', '2026-12-05 10:09'),
                           (903, 903, 'pg_903', 100000, 'CANCELLED', '2026-12-05 10:10', '2026-12-05 10:11', '2026-12-05 10:09')""");
            jdbc.update("""
                    INSERT INTO refund (payment_id, amount, pg_refund_tx_id, reason, refunded_at)
                    VALUES (902, 100000, 'pgc_902', '변심', '2026-12-05 11:00')""");
            Files.writeString(PG_FILES.resolve("pg-transactions-" + day + ".csv"), PgFileLine.HEADER + """

                    pg_901,APPROVE,,901,100000,2500,2026-12-05T10:10
                    pg_902,APPROVE,,902,100000,2500,2026-12-05T10:10
                    pg_902,CANCEL,pgc_902,902,100000,0,2026-12-05T11:00
                    pg_903,APPROVE,,903,100000,2500,2026-12-05T10:10
                    pg_903,CANCEL,pgc_903,903,100000,0,2026-12-05T10:11
                    """);

            run(day, BatchStatus.COMPLETED);
            System.out.println("[자동 취소] 정산 " + settlement(day, 4) + " 리포트 " + report() + " 검산 " + settlementCheck(day));

            assertThat(settlement(day, 4)).containsExactly(300_000L, 200_000L, 5_000L, 2_500L, 92_500L, "CALCULATED");
            assertThat(report()).isEqualTo(Map.of(ReportItem.MATCHED, 3L, ReportItem.SALE, 3L, ReportItem.REFUND, 2L));
            assertThat(settlementCheck(day)).hasSize(7).allSatisfy(row -> assertThat(row).endsWith("SAME"));

            // 자동 취소의 환불 줄이 빠지면(고치기 전 결과) 검산과 리포트가 찾는다
            jdbc.update("DELETE FROM settlement_detail WHERE payment_id = 903 AND line_type = 'REFUND'");
            assertThat(settlementCheck(day)).contains("REFUND line count: 2 1 DIFF");
            assertThat(reporter.count(day)).containsEntry(ReportItem.REFUND_MISSING, 1L);
            // 우리는 자동 취소했는데 PG 취소 줄이 없으면 "우리에만 있는 환불"로 센다
            jdbc.update("DELETE FROM pg_transaction WHERE pg_tx_id = 'pg_903' AND tx_type = 'CANCEL'");
            assertThat(reporter.count(day)).containsEntry(ReportItem.REFUND_OURS_ONLY, 1L)
                    .containsEntry(ReportItem.REFUND_MISSING, 0L);
        } finally {
            jdbc.update("DELETE FROM settlement");   // 다른 테스트는 기획사 3곳만 쓴다
            jdbc.update("DELETE FROM settlement_detail");
            jdbc.update("DELETE FROM refund WHERE payment_id > 900");
            jdbc.update("DELETE FROM payment WHERE id > 900");
            jdbc.update("DELETE FROM reservation WHERE id > 900");
            jdbc.update("DELETE FROM ticket_grade WHERE id = 4");
            jdbc.update("DELETE FROM event WHERE id = 4");
            jdbc.update("DELETE FROM organizer WHERE id = 4");
        }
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
}
