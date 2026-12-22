package io.github.yho7177.ticketrush.settlement.admin;

import java.time.LocalDate;
import java.util.Map;

import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * <pre>
 * POST /api/admin/settlement-jobs?date=2026-11-30   202 시작(또는 실패한 날짜 재시작), 409 실행 중·이미 완료
 * GET  /api/admin/settlement-jobs?date=2026-11-30   마지막 실행 상태와 판정
 * POST /api/admin/settlement-jobs/recover?date=2026-11-30   강제 종료로 "실행 중"에 묶인 기록을 FAILED로 바꾼다(재시작은 따로), 409 살아 있을 수 있음
 * </pre>
 */
@RestController
@RequestMapping("/api/admin/settlement-jobs")
public class SettlementJobController {

    private final SettlementJobService jobs;

    public SettlementJobController(SettlementJobService jobs) {
        this.jobs = jobs;
    }

    @PostMapping
    public ResponseEntity<Map<String, Object>> launch(
            @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate date) {
        boolean restart = jobs.launch(date);
        return ResponseEntity.accepted().body(Map.of("targetDate", date, "restart", restart));
    }

    @GetMapping
    public ResponseEntity<SettlementJobService.Execution> status(
            @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate date) {
        SettlementJobService.Execution last = jobs.lastExecution(date);
        return last == null ? ResponseEntity.notFound().build() : ResponseEntity.ok(last);
    }

    @PostMapping("/recover")
    public ResponseEntity<SettlementJobService.Execution> recover(
            @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate date) {
        SettlementJobService.Execution recovered = jobs.recover(date);
        return recovered == null ? ResponseEntity.notFound().build() : ResponseEntity.ok(recovered);
    }

    @ExceptionHandler({SettlementJobService.AlreadyRunningException.class,
            SettlementJobService.AlreadyCompletedException.class,
            SettlementJobService.NotRecoverableException.class})
    ResponseEntity<Map<String, String>> conflict(RuntimeException e) {
        return ResponseEntity.status(HttpStatus.CONFLICT).body(Map.of("message", e.getMessage()));
    }
}
