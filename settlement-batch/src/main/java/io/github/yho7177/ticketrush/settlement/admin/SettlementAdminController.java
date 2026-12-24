package io.github.yho7177.ticketrush.settlement.admin;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;

import io.github.yho7177.ticketrush.settlement.settle.SettlementPayouts;
import io.github.yho7177.ticketrush.settlement.settle.SettlementRepository;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

/**
 * 날짜별 기획사 정산.
 * <pre>
 * GET /api/admin/settlements?date=2026-11-30                              그날 합계 + 기획사 목록(첫 100곳)
 * GET /api/admin/settlements?date=2026-11-30&afterOrganizerId=100&size=500  다음 쪽(응답의 nextAfterOrganizerId)
 * GET /api/admin/settlements/carryovers                                   다음 정산에서 뺄 음수가 남은 기획사
 * POST /api/admin/settlements/confirm?date=2026-11-30   확정하고 음수를 이월, 409 정산이 끝나지 않음·더 이른 날짜가 미확정
 * POST /api/admin/settlements/pay?date=2026-11-30       지급 표시(송금은 하지 않는다), 409 확정 전
 * </pre>
 */
@RestController
@RequestMapping("/api/admin/settlements")
public class SettlementAdminController {

    private static final int MAX_SIZE = 1_000;

    private final SettlementRepository settlements;
    private final SettlementPayouts payouts;
    private final SettlementJobService jobs;

    public SettlementAdminController(SettlementRepository settlements, SettlementPayouts payouts, SettlementJobService jobs) {
        this.settlements = settlements;
        this.payouts = payouts;
        this.jobs = jobs;
    }

    @GetMapping
    public Response get(@RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate date,
                        @RequestParam(defaultValue = "0") long afterOrganizerId,
                        @RequestParam(defaultValue = "100") int size) {
        checkSize(size);
        List<SettlementRepository.Row> items = settlements.find(date, afterOrganizerId, size);
        Long next = items.size() == size ? items.getLast().organizerId() : null;
        return new Response(date, jobs.lastExecution(date), settlements.totals(date), items, next);
    }

    @GetMapping("/carryovers")
    public CarryoverResponse carryovers(@RequestParam(defaultValue = "0") long afterOrganizerId,
                                        @RequestParam(defaultValue = "100") int size) {
        checkSize(size);
        List<SettlementRepository.Carryover> items = settlements.carryovers(afterOrganizerId, size);
        return new CarryoverResponse(items, items.size() == size ? items.getLast().organizerId() : null);
    }

    @PostMapping("/confirm")
    public ChangeResponse confirm(@RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate date) {
        requireCompleted(date);
        return new ChangeResponse(date, payouts.confirm(date), settlements.totals(date));
    }

    @PostMapping("/pay")
    public ChangeResponse pay(@RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate date) {
        requireCompleted(date);
        return new ChangeResponse(date, payouts.markPaid(date), settlements.totals(date));
    }

    /** 실패하거나 도는 중인 날짜는 합계가 아직 바뀔 수 있다. 완료된 날짜는 다시 실행되지 않는다 */
    private void requireCompleted(LocalDate date) {
        SettlementJobService.Execution last = jobs.lastExecution(date);
        if (last == null || !"COMPLETED".equals(last.status())) {
            throw new SettlementPayouts.NotPayableException(
                    "%s 정산 Job이 완료되지 않았습니다: %s".formatted(date, last == null ? "실행 기록 없음" : last.status()));
        }
    }

    private static void checkSize(int size) {
        if (size < 1 || size > MAX_SIZE) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "size는 1~" + MAX_SIZE);
        }
    }

    @ExceptionHandler(SettlementPayouts.NotPayableException.class)
    ResponseEntity<Map<String, String>> conflict(SettlementPayouts.NotPayableException e) {
        return ResponseEntity.status(HttpStatus.CONFLICT).body(Map.of("message", e.getMessage()));
    }

    /** @param changed 이번 호출로 상태가 바뀐 기획사 수. 같은 날짜를 다시 부르면 0 */
    public record ChangeResponse(LocalDate date, int changed, SettlementRepository.Totals totals) {
    }

    public record CarryoverResponse(List<SettlementRepository.Carryover> items, Long nextAfterOrganizerId) {
    }

    public record Response(LocalDate date, SettlementJobService.Execution job, SettlementRepository.Totals totals,
                           List<SettlementRepository.Row> items, Long nextAfterOrganizerId) {
    }
}
