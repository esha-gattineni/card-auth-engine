package com.cardauth.engine.settlement;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class SettlementController {

    private final SettlementService settlement;

    public SettlementController(SettlementService settlement) {
        this.settlement = settlement;
    }

    public record Resolution(@NotBlank @Size(max = 100) String by, @NotBlank @Size(max = 500) String resolution) {
    }

    /** The network's daily file, as text. Sending the same file again is safe. */
    @PostMapping(path = "/settlement/files", consumes = {"text/csv", "text/plain"})
    public SettlementRun process(@RequestBody String file) {
        return settlement.process(file);
    }

    @GetMapping("/settlement/runs")
    public List<SettlementRun> recent(@RequestParam(defaultValue = "20") int limit) {
        return settlement.recent(Math.clamp(limit, 1, 200));
    }

    @GetMapping("/settlement/runs/{id}")
    public SettlementRun get(@PathVariable UUID id) {
        return settlement.get(id);
    }

    @PostMapping("/settlement/breaks/{id}/resolve")
    public SettlementRun resolve(@PathVariable UUID id, @Valid @RequestBody Resolution request) {
        return settlement.resolve(id, request.by(), request.resolution());
    }

    /** Demo only: the file the network would send for a day (today, UTC, if left out). */
    @GetMapping(path = "/simulator/settlement-file", produces = "text/csv")
    public String simulateFile(
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate date,
            @RequestParam(name = "with_mistakes", defaultValue = "false") boolean withMistakes) {
        return settlement.simulateFile(date == null ? LocalDate.now(ZoneOffset.UTC) : date, withMistakes);
    }
}
