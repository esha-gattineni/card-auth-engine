package com.cardauth.engine.reconciliation;

import com.cardauth.engine.security.Caller;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import java.util.List;
import java.util.UUID;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class ReconciliationController {

    private final ReconciliationService reconciliation;
    private final ExampleCases examples;

    public ReconciliationController(ReconciliationService reconciliation, ExampleCases examples) {
        this.reconciliation = reconciliation;
        this.examples = examples;
    }

    /** @param correctBooks true to also add the ledger entry that brings our books in line */
    public record Resolution(@NotBlank @Size(max = 500) String note,
                             boolean correctBooks) {
    }

    /** The network's clearing file, as text. Sending the same file again is safe. */
    @PostMapping(path = "/reconciliation/files", consumes = {"text/csv", "text/plain"})
    public ReconciliationRun process(@RequestBody String file) {
        return reconciliation.process(file);
    }

    @GetMapping("/reconciliation/runs")
    public List<ReconciliationRun> recent(@RequestParam(defaultValue = "20") int limit) {
        return reconciliation.recent(Math.clamp(limit, 1, 200));
    }

    @GetMapping("/reconciliation/runs/{id}")
    public ReconciliationRun get(@PathVariable UUID id) {
        return reconciliation.get(id);
    }

    /** Signed with the name from the login, never one from the request. */
    @PostMapping("/reconciliation/discrepancies/{id}/resolve")
    public ReconciliationRun resolve(@PathVariable UUID id, @Valid @RequestBody Resolution request) {
        return reconciliation.resolve(id, Caller.current(), request.note(), request.correctBooks());
    }

    /** Demo only: today's file from a network that agrees with us about everything. */
    @GetMapping(path = "/simulator/clearing-file", produces = "text/csv")
    public String simulateFile() {
        return reconciliation.simulateFile();
    }

    /** Demo only: makes the payments for the five example cases and returns a file with them and today's other charges. */
    @PostMapping(path = "/simulator/reconciliation-examples", produces = "text/csv")
    public String examples() {
        return reconciliation.addUnclearedCharges(examples.create(Long.toString(System.currentTimeMillis(), 36)));
    }
}
