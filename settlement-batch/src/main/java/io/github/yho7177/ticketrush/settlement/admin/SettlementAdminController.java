package io.github.yho7177.ticketrush.settlement.admin;

import java.time.LocalDate;
import java.util.List;

import io.github.yho7177.ticketrush.settlement.settle.SettlementRepository;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

/**
 * 날짜별 기획사 정산.
 * <pre>
 * GET /api/admin/settlements?date=2026-11-30                              그날 합계 + 기획사 목록(첫 100곳)
 * GET /api/admin/settlements?date=2026-11-30&afterOrganizerId=100&size=500  다음 쪽(응답의 nextAfterOrganizerId)
 * </pre>
 */
@RestController
@RequestMapping("/api/admin/settlements")
public class SettlementAdminController {

    private static final int MAX_SIZE = 1_000;

    private final SettlementRepository settlements;
    private final SettlementJobService jobs;

    public SettlementAdminController(SettlementRepository settlements, SettlementJobService jobs) {
        this.settlements = settlements;
        this.jobs = jobs;
    }

    @GetMapping
    public Response get(@RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate date,
                        @RequestParam(defaultValue = "0") long afterOrganizerId,
                        @RequestParam(defaultValue = "100") int size) {
        if (size < 1 || size > MAX_SIZE) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "size는 1~" + MAX_SIZE);
        }
        List<SettlementRepository.Row> items = settlements.find(date, afterOrganizerId, size);
        Long next = items.size() == size ? items.getLast().organizerId() : null;
        return new Response(date, jobs.lastExecution(date), settlements.totals(date), items, next);
    }

    public record Response(LocalDate date, SettlementJobService.Execution job, SettlementRepository.Totals totals,
                           List<SettlementRepository.Row> items, Long nextAfterOrganizerId) {
    }
}
