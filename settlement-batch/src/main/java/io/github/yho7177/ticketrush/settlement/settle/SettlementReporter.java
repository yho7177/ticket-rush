package io.github.yho7177.ticketrush.settlement.settle;

import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Collectors;

import io.github.yho7177.ticketrush.domain.settlement.ReconciliationResultType;
import io.github.yho7177.ticketrush.settlement.reconcile.ReconciliationRepository;
import io.github.yho7177.ticketrush.settlement.reconcile.ReconciliationSummary;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.batch.core.job.JobExecution;
import org.springframework.batch.core.step.StepExecution;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * 하루 정산의 결과를 세어 로그와 지표로 남긴다. 아무것도 고치지 않고, 확인할 것이 있어도 Job을 실패시키지 않는다.
 * <ul>
 *   <li>{@code settlement_report{item}}: 마지막 리포트의 항목별 건수({@link ReportItem})</li>
 *   <li>{@code settlement_step_duration_seconds{step}}: 마지막 실행의 Step별 소요 시간. step="job"은 Job 전체</li>
 * </ul>
 */
@Component
public class SettlementReporter {

    private static final Logger log = LoggerFactory.getLogger(SettlementReporter.class);

    private final JdbcTemplate jdbc;
    private final ReconciliationRepository reconciliation;
    private final MeterRegistry registry;
    private final Map<ReportItem, AtomicLong> gauges = new EnumMap<>(ReportItem.class);
    private final Map<String, AtomicLong> durations = new ConcurrentHashMap<>();

    public SettlementReporter(JdbcTemplate jdbc, ReconciliationRepository reconciliation, MeterRegistry registry) {
        this.jdbc = jdbc;
        this.reconciliation = reconciliation;
        this.registry = registry;
        for (ReportItem item : ReportItem.values()) {
            AtomicLong value = new AtomicLong();
            gauges.put(item, value);
            Gauge.builder("settlement.report", value, AtomicLong::get)
                    .tag("item", item.name())
                    .description("마지막 정산 리포트의 항목별 건수")
                    .register(registry);
        }
    }

    void report(LocalDate date, JobExecution job) {
        Map<ReportItem, Long> counts = count(date);
        counts.forEach((item, n) -> gauges.get(item).set(n));
        log.info("[정산 리포트] targetDate={} {}", date, describe(counts, false));
        String toCheck = describe(counts, true);
        if (!toCheck.isEmpty()) {
            log.warn("[정산 확인 필요] targetDate={} {}", date, toCheck);
        }
        reportDurations(date, job);
    }

    private static String describe(Map<ReportItem, Long> counts, boolean needsCheck) {
        return counts.entrySet().stream()
                .filter(e -> e.getKey().needsCheck() == needsCheck && !(needsCheck && e.getValue() == 0))
                .map(e -> "%s %,d".formatted(e.getKey().label(), e.getValue()))
                .collect(Collectors.joining(", "));
    }

    Map<ReportItem, Long> count(LocalDate date) {
        Map<ReportItem, Long> counts = new EnumMap<>(ReportItem.class);
        ReconciliationSummary summary = reconciliation.summary(date);
        counts.put(ReportItem.MATCHED, summary.counts().get(ReconciliationResultType.MATCHED));
        counts.put(ReportItem.MISMATCH, summary.mismatches());
        counts.put(ReportItem.SKIPPED,
                jdbc.queryForObject("SELECT COUNT(*) FROM batch_skip_log WHERE settle_date = ?", Long.class, date));

        long[] sale = countSales(date);
        long[] refund = countRefunds(date);
        counts.put(ReportItem.SALE_MISSING, sale[2]);
        counts.put(ReportItem.REFUND_MISSING, refund[2]);
        counts.put(ReportItem.OTHER_DATE, sale[1] + refund[1]);
        counts.put(ReportItem.REFUND_PG_ONLY, refund[3]);
        counts.put(ReportItem.REFUND_SALE_EXCLUDED, refund[4]);
        counts.put(ReportItem.REFUND_WAITING_SALE, refund[5]);
        counts.put(ReportItem.REFUND_OURS_ONLY, countRefundsOnlyOurs(date));

        // 상세 줄은 한 번만 훑어 줄 수와 기획사별 합계를 같이 얻는다
        long[] lines = new long[2];
        Map<Long, List<Long>> fromDetail = new HashMap<>();
        jdbc.query("""
                SELECT organizer_id, SUM(line_type = 'SALE'), SUM(line_type = 'REFUND'),
                       SUM(IF(line_type = 'SALE', gross_amount, 0)), -SUM(IF(line_type = 'REFUND', gross_amount, 0)),
                       SUM(platform_fee), SUM(pg_fee), SUM(net_amount)
                  FROM settlement_detail WHERE settle_date = ? GROUP BY organizer_id""",
                rs -> {
                    lines[0] += rs.getLong(2);
                    lines[1] += rs.getLong(3);
                    fromDetail.put(rs.getLong(1), List.of(rs.getLong(4), rs.getLong(5), rs.getLong(6), rs.getLong(7), rs.getLong(8)));
                }, date);
        counts.put(ReportItem.SALE, lines[0]);
        counts.put(ReportItem.REFUND, lines[1]);
        counts.put(ReportItem.STALE_LINE, lines[0] - sale[0] + lines[1] - refund[0]);
        counts.put(ReportItem.ORGANIZER_DIFF, countOrganizerDiffs(date, fromDetail));
        return counts;
    }

    /** MATCHED 거래의 판매 줄: 그날 있음, 다른 날짜에 있음, 없는데 skip 기록도 없음 */
    private long[] countSales(LocalDate date) {
        return jdbc.queryForObject("""
                SELECT COALESCE(SUM(d.settle_date = r.settle_date), 0), COALESCE(SUM(d.settle_date <> r.settle_date), 0),
                       COALESCE(SUM(d.pg_tx_id IS NULL AND k.item_key IS NULL), 0)
                  FROM reconciliation_result r
                  LEFT JOIN settlement_detail d ON d.pg_tx_id = r.pg_tx_id AND d.line_type = 'SALE'
                  LEFT JOIN batch_skip_log k
                         ON k.settle_date = r.settle_date AND k.step_name = 'saleDetailWorker' AND k.item_key = r.pg_tx_id
                 WHERE r.settle_date = ? AND r.result_type = 'MATCHED'""",
                (rs, i) -> new long[] {rs.getLong(1), rs.getLong(2), rs.getLong(3)}, date);
    }

    /**
     * 그날 PG 취소 줄이 어떻게 됐는지: 그날 차감, 다른 날짜에 차감됨, 이유 없이 빠짐, 우리는 취소하지 않음,
     * 판매가 불일치라 판매 줄 없음, 그 밖에 판매 줄 없음. 뒤 넷은 서로 겹치지 않는다.
     * p는 우리도 취소한 결제다: 취소 번호가 같은 refund가 있거나, refund 없이 CANCELLED인 자동 취소(ADR 0027).
     */
    private long[] countRefunds(LocalDate date) {
        return jdbc.queryForObject("""
                SELECT COALESCE(SUM(f.settle_date = t.settle_date), 0), COALESCE(SUM(f.settle_date <> t.settle_date), 0),
                       COALESCE(SUM(s.pg_tx_id IS NOT NULL AND f.pg_tx_id IS NULL AND k.item_key IS NULL), 0),
                       COALESCE(SUM(p.id IS NULL), 0),
                       COALESCE(SUM(p.id IS NOT NULL AND s.pg_tx_id IS NULL AND COALESCE(m.result_type, 'MATCHED') <> 'MATCHED'), 0),
                       COALESCE(SUM(p.id IS NOT NULL AND s.pg_tx_id IS NULL AND COALESCE(m.result_type, 'MATCHED') = 'MATCHED'), 0)
                  FROM pg_transaction t
                  LEFT JOIN payment p ON p.pg_tx_id = t.pg_tx_id
                        AND (EXISTS (SELECT 1 FROM refund r WHERE r.payment_id = p.id AND r.pg_refund_tx_id = t.cancel_tx_id)
                             OR (p.status = 'CANCELLED' AND NOT EXISTS (SELECT 1 FROM refund r WHERE r.payment_id = p.id)))
                  LEFT JOIN reconciliation_result m ON m.settle_date = DATE(p.approved_at) AND m.pg_tx_id = t.pg_tx_id
                  LEFT JOIN settlement_detail s
                         ON s.pg_tx_id = t.pg_tx_id AND s.line_type = 'SALE' AND s.payment_id = p.id
                  LEFT JOIN settlement_detail f ON f.pg_tx_id = t.pg_tx_id AND f.line_type = 'REFUND'
                  LEFT JOIN batch_skip_log k
                         ON k.settle_date = t.settle_date AND k.step_name = 'refundDetailStep' AND k.item_key = t.pg_tx_id
                 WHERE t.settle_date = ? AND t.tx_type = 'CANCEL'""",
                (rs, i) -> new long[] {rs.getLong(1), rs.getLong(2), rs.getLong(3), rs.getLong(4), rs.getLong(5), rs.getLong(6)},
                date);
    }

    /**
     * 그날 우리가 환불(자동 취소 포함)했는데 PG 취소 줄이 없는 것. 자정을 넘긴 환불은 PG 쪽 날짜가 하루 이를 수 있어
     * 전날 파일도 본다. PG 쪽이 하루 늦으면 오늘은 여기에 세고, 다음 날 정산에서 차감된다.
     */
    private long countRefundsOnlyOurs(LocalDate date) {
        long refunds = jdbc.queryForObject("""
                SELECT COUNT(*)
                  FROM refund r
                  JOIN payment p ON p.id = r.payment_id
                  LEFT JOIN pg_transaction t ON t.settle_date = ? AND t.pg_tx_id = p.pg_tx_id
                        AND t.tx_type = 'CANCEL' AND t.cancel_tx_id = r.pg_refund_tx_id
                  LEFT JOIN pg_transaction y ON y.settle_date = ? AND y.pg_tx_id = p.pg_tx_id
                        AND y.tx_type = 'CANCEL' AND y.cancel_tx_id = r.pg_refund_tx_id
                 WHERE r.refunded_at >= ? AND r.refunded_at < ? AND t.id IS NULL AND y.id IS NULL""",
                Long.class, date, date.minusDays(1), date.atStartOfDay(), date.plusDays(1).atStartOfDay());
        // 자동 취소는 refund가 없고 취소 번호도 저장하지 않아 거래 번호로만 찾는다
        long autoCancelled = jdbc.queryForObject("""
                SELECT COUNT(*)
                  FROM payment p
                 WHERE p.status = 'CANCELLED' AND p.cancelled_at >= ? AND p.cancelled_at < ?
                   AND NOT EXISTS (SELECT 1 FROM refund r WHERE r.payment_id = p.id)
                   AND NOT EXISTS (SELECT 1 FROM pg_transaction t WHERE t.settle_date IN (?, ?)
                                    AND t.pg_tx_id = p.pg_tx_id AND t.tx_type = 'CANCEL')""",
                Long.class, date.atStartOfDay(), date.plusDays(1).atStartOfDay(), date, date.minusDays(1));
        return refunds + autoCancelled;
    }

    private long countOrganizerDiffs(LocalDate date, Map<Long, List<Long>> fromDetail) {
        Map<Long, List<Long>> stored = new HashMap<>();
        jdbc.query("""
                SELECT organizer_id, total_sales, total_refunds, platform_fee, pg_fee, payout_amount
                  FROM settlement WHERE settle_date = ?""",
                rs -> {
                    stored.put(rs.getLong(1), List.of(rs.getLong(2), rs.getLong(3), rs.getLong(4), rs.getLong(5), rs.getLong(6)));
                }, date);
        long same = fromDetail.entrySet().stream().filter(e -> e.getValue().equals(stored.get(e.getKey()))).count();
        long onlyStored = stored.keySet().stream().filter(id -> !fromDetail.containsKey(id)).count();
        return fromDetail.size() - same + onlyStored;
    }

    /** 이번 실행에서 돈 Step만 나온다. 재시작이면 지난 실행에서 끝난 Step은 빠진다 */
    private void reportDurations(LocalDate date, JobExecution job) {
        StringBuilder steps = new StringBuilder();
        for (StepExecution step : job.getStepExecutions()) {
            // "saleDetailWorker:p3" 같은 파티션은 부모 Step에 합쳐져 있다
            if (step.getStepName().contains(":") || step.getEndTime() == null) {
                continue;
            }
            Duration took = Duration.between(step.getStartTime(), step.getEndTime());
            recordDuration(step.getStepName(), took);
            steps.append(", %s %.1f초(%,d건)".formatted(step.getStepName(), took.toMillis() / 1000.0, step.getWriteCount()));
        }
        Duration total = Duration.between(job.getStartTime(), LocalDateTime.now());
        recordDuration("job", total);
        log.info("[정산 시간] targetDate={} 전체 {}초{}", date, "%.1f".formatted(total.toMillis() / 1000.0), steps);
    }

    private void recordDuration(String step, Duration took) {
        durations.computeIfAbsent(step, name -> {
            AtomicLong millis = new AtomicLong();
            Gauge.builder("settlement.step.duration", millis, v -> v.get() / 1000.0)
                    .tag("step", name)
                    .baseUnit("seconds")
                    .description("마지막 실행의 Step별 소요 시간")
                    .register(registry);
            return millis;
        }).set(took.toMillis());
    }
}
