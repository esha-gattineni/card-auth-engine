package com.cardauth.engine.reconciliation;

import com.cardauth.engine.error.ApiException;
import com.cardauth.engine.security.Caller;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Semaphore;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class ReconciliationController {

    /** Each file being compared holds a database connection, and payments need those too. */
    static final int FILES_AT_ONCE = 3;

    private final Semaphore fileSlots = new Semaphore(FILES_AT_ONCE);
    private final ReconciliationService reconciliation;
    private final InvestigationService investigations;
    private final RandomExamples examples;

    public ReconciliationController(ReconciliationService reconciliation, InvestigationService investigations,
                                    RandomExamples examples) {
        this.reconciliation = reconciliation;
        this.investigations = investigations;
        this.examples = examples;
    }

    /** @param correctBooks true to also add the ledger entry that brings our books in line */
    public record Resolution(@NotBlank @Size(max = 500) String note,
                             boolean correctBooks) {
    }

    /** The network's clearing file, as text. Sending the same file again is safe. */
    @PostMapping(path = "/reconciliation/files", consumes = {"text/csv", "text/plain"})
    public ReconciliationRun process(@RequestBody String file) {
        if (!fileSlots.tryAcquire()) {
            throw new ApiException(HttpStatus.TOO_MANY_REQUESTS, "too_many_files",
                    "Other files are being compared right now. Try again in a moment");
        }
        try {
            return reconciliation.process(file);
        } finally {
            fileSlots.release();
        }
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

    /** Asks the AI what probably happened. Takes a few seconds, and only gives advice. */
    @PostMapping("/reconciliation/discrepancies/{id}/investigate")
    public Investigation investigate(@PathVariable UUID id) {
        return investigations.investigate(id, Caller.current());
    }

    @GetMapping("/reconciliation/runs/{id}/investigations")
    public List<Investigation> investigations(@PathVariable UUID id) {
        return investigations.forRun(id);
    }

    @GetMapping("/reconciliation/investigator")
    public InvestigationService.Availability investigator() {
        return investigations.availability();
    }

    /** Demo only: today's file from a network that agrees with us about everything. */
    @GetMapping(path = "/simulator/clearing-file", produces = "text/csv")
    public String simulateFile() {
        return reconciliation.simulateFile();
    }

    /** Demo only: makes new example mismatches and returns a file with them and today's other charges. */
    @PostMapping(path = "/simulator/reconciliation-examples", produces = "text/csv")
    public String examples() {
        RandomExamples.Example example = examples.create();
        return reconciliation.addUnclearedCharges(example.file(), example.leftOut());
    }
}
