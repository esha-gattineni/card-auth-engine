package com.cardauth.engine.reconciliation;

import com.cardauth.engine.config.AppProperties;
import com.cardauth.engine.error.ApiException;
import com.cardauth.engine.error.NotFoundException;
import com.cardauth.engine.reconciliation.InvestigatorClient.Answer;
import com.cardauth.engine.reconciliation.ReconciliationRun.Discrepancy;
import com.cardauth.engine.security.Caller;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Asks the AI investigator about a discrepancy and saves its answer. The answer is advice: this
 * class can't resolve anything or touch the ledger. See docs/investigator.md.
 */
@Service
public class InvestigationService {

    private static final Logger log = LoggerFactory.getLogger(InvestigationService.class);

    /** Whether the investigator is set up, and how many more times it can be asked today. */
    public record Availability(boolean enabled, int leftToday) {
    }

    private final InvestigationRepository investigations;
    private final ReconciliationRepository discrepancies;
    private final InvestigatorClient investigator;
    private final AppProperties.Investigator settings;
    private final TransactionTemplate tx;

    public InvestigationService(InvestigationRepository investigations, ReconciliationRepository discrepancies,
                                InvestigatorClient investigator, AppProperties properties, TransactionTemplate tx) {
        this.investigations = investigations;
        this.discrepancies = discrepancies;
        this.investigator = investigator;
        this.settings = properties.investigator();
        this.tx = tx;
    }

    public Availability availability() {
        return new Availability(settings.enabled(),
                Math.max(0, settings.dailyLimit() - investigations.startedToday()));
    }

    public List<Investigation> forRun(UUID runId) {
        return investigations.finishedForRun(runId);
    }

    /** Asking again returns the saved answer. No database transaction is open while the AI works. */
    public Investigation investigate(UUID discrepancyId, Caller by) {
        Optional<Investigation> saved = tx.execute(s -> startOrFindAnswer(discrepancyId, by));
        if (saved.isPresent()) {
            return saved.get();
        }
        UUID id = investigations.current(discrepancyId).orElseThrow().id();
        try {
            Answer answer = investigator.investigate(discrepancyId);
            investigations.finish(id, answer); // the table refuses an incomplete or unknown answer
        } catch (RuntimeException e) {
            log.warn("Investigation {} of discrepancy {} failed", id, discrepancyId, e);
            investigations.fail(id);
            throw new ApiException(HttpStatus.BAD_GATEWAY, "investigation_failed",
                    "The AI couldn't finish this one. Nothing was changed. You can try again or decide yourself");
        }
        return investigations.current(discrepancyId).orElseThrow();
    }

    private Optional<Investigation> startOrFindAnswer(UUID discrepancyId, Caller by) {
        investigations.lockForStarting();
        investigations.giveUpOnStuck(settings.timeoutSeconds() + 30);
        Discrepancy d = discrepancies.lockDiscrepancy(discrepancyId)
                .orElseThrow(() -> new NotFoundException("discrepancy", discrepancyId));
        Optional<Investigation> current = investigations.current(discrepancyId);
        if (current.isPresent()) {
            if (current.get().status().equals("running")) {
                throw new ApiException(HttpStatus.CONFLICT, "already_investigating",
                        "The AI is already looking into this one");
            }
            return current;
        }
        if (d.isResolved()) {
            throw new ApiException(HttpStatus.CONFLICT, "already_resolved", "Someone already resolved this");
        }
        if (!settings.enabled()) {
            throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "investigator_off", "The AI investigator isn't set up");
        }
        if (investigations.startedToday() >= settings.dailyLimit()) {
            throw new ApiException(HttpStatus.TOO_MANY_REQUESTS, "daily_limit",
                    "The AI has reached its limit for today. It starts again tomorrow");
        }
        investigations.start(discrepancyId, by.name());
        return Optional.empty();
    }
}
