package io.github.yho7177.ticketrush.mockpg.generate;

import java.time.LocalDate;

import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * POST /admin/pg-files?date=2026-11-30&seed=42[&overwrite=true]
 * 승인 결제 CSV로 그날 PG 거래 파일과 정답지를 만들고 요약을 돌려준다. 파일이 있으면 409(overwrite=true면 덮어쓴다).
 */
@RestController
@RequestMapping("/admin/pg-files")
public class PgFileGeneratorController {

    private final PgFileGenerator generator;

    public PgFileGeneratorController(PgFileGenerator generator) {
        this.generator = generator;
    }

    @PostMapping
    PgFileGenerator.Summary generate(@RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate date,
                                     @RequestParam long seed,
                                     @RequestParam(defaultValue = "false") boolean overwrite) {
        return generator.generate(date, seed, overwrite);
    }

    @ExceptionHandler(IllegalStateException.class)
    ResponseEntity<String> conflict(IllegalStateException e) {
        return ResponseEntity.status(409).body(e.getMessage());
    }

    @ExceptionHandler(IllegalArgumentException.class)
    ResponseEntity<String> badRequest(IllegalArgumentException e) {
        return ResponseEntity.badRequest().body(e.getMessage());
    }
}
