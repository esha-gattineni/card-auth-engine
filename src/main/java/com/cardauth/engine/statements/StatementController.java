package com.cardauth.engine.statements;

import java.time.YearMonth;
import java.time.ZoneOffset;
import java.util.UUID;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class StatementController {

    private final StatementService statements;

    public StatementController(StatementService statements) {
        this.statements = statements;
    }

    /** {@code month} is like 2026-01; this month if left out. */
    @GetMapping("/companies/{id}/statement")
    public Statement statement(@PathVariable UUID id, @RequestParam(required = false) YearMonth month) {
        return statements.statement(id, orNow(month));
    }

    @GetMapping(path = "/companies/{id}/statement.csv", produces = "text/csv;charset=UTF-8")
    public ResponseEntity<String> csv(@PathVariable UUID id, @RequestParam(required = false) YearMonth month) {
        YearMonth m = orNow(month);
        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"statement-" + m + ".csv\"")
                .body(statements.csv(id, m));
    }

    private static YearMonth orNow(YearMonth month) {
        return month == null ? YearMonth.now(ZoneOffset.UTC) : month;
    }
}
