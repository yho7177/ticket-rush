package io.github.yho7177.ticketrush.settlement.admin;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;

import io.github.yho7177.ticketrush.domain.settlement.ReconciliationResultType;
import io.github.yho7177.ticketrush.settlement.reconcile.ReconciliationProperties;
import io.github.yho7177.ticketrush.settlement.reconcile.ReconciliationRepository;
import io.github.yho7177.ticketrush.settlement.reconcile.ReconciliationSummary;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

/**
 * 날짜별 대사 결과와 불일치 목록.
 * <pre>
 * GET /api/admin/reconciliations?date=2026-11-30                     유형별 건수 + 불일치 목록(첫 100건)
 * GET /api/admin/reconciliations?date=2026-11-30&type=AMOUNT_MISMATCH 한 유형만
 * GET /api/admin/reconciliations?date=2026-11-30&afterPgTxId=pg_20261130_000123456&size=500  다음 쪽(응답의 nextAfterPgTxId)
 * </pre>
 * 목록은 거래 번호(PK) 기준 키셋 페이지다. OFFSET은 뒤쪽 페이지일수록 앞의 행을 다 읽고 버린다.
 */
@RestController
@RequestMapping("/api/admin/reconciliations")
public class ReconciliationAdminController {

    private static final int MAX_SIZE = 1_000;

    private final ReconciliationRepository results;
    private final SettlementJobService jobs;
    private final ReconciliationProperties properties;

    public ReconciliationAdminController(ReconciliationRepository results, SettlementJobService jobs,
                                         ReconciliationProperties properties) {
        this.results = results;
        this.jobs = jobs;
        this.properties = properties;
    }

    @GetMapping
    public Response get(@RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate date,
                        @RequestParam(required = false) ReconciliationResultType type,
                        @RequestParam(defaultValue = "") String afterPgTxId,
                        @RequestParam(defaultValue = "100") int size) {
        if (size < 1 || size > MAX_SIZE) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "size는 1~" + MAX_SIZE);
        }
        ReconciliationSummary summary = results.summary(date);
        List<ReconciliationRepository.Row> items = results.find(date, type, afterPgTxId, size);
        String nextAfterPgTxId = items.size() == size ? items.getLast().pgTxId() : null;
        return new Response(date, jobs.lastExecution(date), summary.total(), summary.mismatches(),
                summary.mismatchRatio(), properties.mismatchThreshold(), summary.counts(),
                type == null ? "MISMATCHES" : type.name(), items, nextAfterPgTxId);
    }

    public record Response(LocalDate date, SettlementJobService.Execution job, long total, long mismatches,
                           BigDecimal mismatchRatio, BigDecimal threshold, Map<ReconciliationResultType, Long> counts,
                           String listed, List<ReconciliationRepository.Row> items, String nextAfterPgTxId) {
    }
}
