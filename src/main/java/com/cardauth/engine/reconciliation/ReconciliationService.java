package com.cardauth.engine.reconciliation;

import com.cardauth.engine.authorization.ClearingService;
import com.cardauth.engine.config.AppProperties;
import com.cardauth.engine.error.ApiException;
import com.cardauth.engine.error.NotFoundException;
import com.cardauth.engine.reconciliation.ReconciliationRules.Facts;
import com.cardauth.engine.reconciliation.ReconciliationRules.Finding;
import com.cardauth.engine.reconciliation.ReconciliationRun.Discrepancy;
import com.cardauth.engine.security.Caller;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Compares the network's clearing file with our authorizations and charges, and explains every
 * difference. Finding a difference never moves money. A person resolves each one, and only if
 * they ask for it does a new ledger entry bring our books in line. See docs/reconciliation.md.
 */
@Service
public class ReconciliationService {

    /** Charges still being saved at this very moment could be missed, so a file is cut slightly in the past. */
    private static final int CUTOFF_LAG_SECONDS = 5;

    private final ReconciliationRepository runs;
    private final ClearingService clearing;
    private final int clearingDueDays;

    public ReconciliationService(ReconciliationRepository runs, ClearingService clearing, AppProperties properties) {
        this.runs = runs;
        this.clearing = clearing;
        this.clearingDueDays = properties.clearingDueDays();
    }

    // ---- detect ---------------------------------------------------------

    /** Compares a file with our books. The same file again returns the first result. */
    @Transactional
    public ReconciliationRun process(String text) {
        ClearingFile file = ClearingFile.parse(text);
        String sha256 = sha256(text);
        runs.lockForProcessing(); // one file at a time, so a record repeated in two files can't slip through
        Optional<UUID> earlier = runs.findBySha(sha256);
        if (earlier.isPresent()) {
            return get(earlier.get());
        }

        UUID runId = runs.insertRun(file, sha256);
        runs.insertPresentments(runId, file.presentments());

        List<Finding> findings = new ArrayList<>();
        int matched = 0;
        for (Facts facts : runs.facts(runId)) {
            Optional<Finding> finding = ReconciliationRules.check(facts);
            finding.ifPresent(findings::add);
            matched += finding.isEmpty() ? 1 : 0;
        }
        findings.addAll(runs.chargesNeverCleared(startOf(file.businessDate()), file.cutoff()));
        findings.addAll(runs.approvalsNeverCleared(file.cutoff(), clearingDueDays));

        runs.insertDiscrepancies(runId, findings);
        runs.setMatched(runId, matched);
        return get(runId);
    }

    @Transactional(readOnly = true)
    public List<ReconciliationRun> recent(int limit) {
        return runs.recent(limit);
    }

    @Transactional(readOnly = true)
    public ReconciliationRun get(UUID id) {
        return runs.find(id).orElseThrow(() -> new NotFoundException("reconciliation_run", id));
    }

    // ---- resolve --------------------------------------------------------

    /** What a resolution did to our books. */
    record BooksChange(String action, Long correctionMinor, List<UUID> ledgerTransactionIds) {
        static final BooksChange NONE = new BooksChange("none", null, List.of());
    }

    /**
     * A person's decision about a discrepancy. It is recorded once and can't be edited.
     *
     * @param correctBooks add the ledger entry that brings our books in line with the network.
     *                     Nothing already in the ledger is changed. The amount is worked out here
     *                     from the books as they are now, never typed in.
     */
    @Transactional
    public ReconciliationRun resolve(UUID discrepancyId, Caller by, String note, boolean correctBooks) {
        Discrepancy d = runs.lockDiscrepancy(discrepancyId)
                .orElseThrow(() -> new NotFoundException("discrepancy", discrepancyId));
        if (d.isResolved()) {
            throw new ApiException(HttpStatus.CONFLICT, "already_resolved", "Someone already resolved this");
        }
        BooksChange change = correctBooks ? correctBooks(d) : BooksChange.NONE;
        runs.resolve(discrepancyId, by, note.strip(), change);
        return get(d.runId());
    }

    private BooksChange correctBooks(Discrepancy d) {
        if (!d.canCorrectBooks()) {
            throw new ApiException(HttpStatus.UNPROCESSABLE_ENTITY, "nothing_to_correct",
                    "Our books are already right for this one, so there is nothing to correct");
        }
        UUID authorizationId = d.authorizationId();
        // Locked before reading what's booked, so a charge arriving right now can't be counted twice
        boolean open = clearing.lockAndCheckOpen(authorizationId);
        if (d.kind() == DiscrepancyKind.MISSING_CLEARING && runs.hasArrived(d)) {
            throw new ApiException(HttpStatus.CONFLICT, "clearing_arrived",
                    "The network has sent this clearing record since, so our books shouldn't be changed");
        }

        if (d.clearingId() == null) {
            if (!open) {
                throw alreadyMatches();
            }
            clearing.reverse(authorizationId);
            return changed("hold_released", null, authorizationId);
        }

        long shouldBe = d.presentedMinor() == null ? 0 : d.presentedMinor();
        long booked = runs.bookedMinor(d.clearingId());
        long correction = shouldBe - booked;
        if (correction == 0) {
            throw alreadyMatches();
        }
        if (booked == 0 && open) {
            // A charge we never received: record it the normal way, which also uses up its hold
            clearing.capture(authorizationId, d.clearingId(), shouldBe, false);
            return changed("charge_recorded", null, authorizationId);
        }
        clearing.correctCharge(authorizationId, correction);
        return changed("charge_corrected", correction, authorizationId);
    }

    private BooksChange changed(String action, Long correctionMinor, UUID authorizationId) {
        return new BooksChange(action, correctionMinor, runs.ledgerTransactionsPostedNow(authorizationId));
    }

    private static ApiException alreadyMatches() {
        return new ApiException(HttpStatus.CONFLICT, "books_already_match",
                "Our books have changed since and already match, so resolve this with a note only");
    }

    // ---- demo -----------------------------------------------------------

    /** Plays a card network that agrees with us: today's file, with every charge it hasn't sent yet. */
    @Transactional(readOnly = true)
    public String simulateFile() {
        Instant cutoff = Instant.now().minusSeconds(CUTOFF_LAG_SECONDS).truncatedTo(ChronoUnit.MILLIS);
        LocalDate date = LocalDate.ofInstant(cutoff, ZoneOffset.UTC);
        return new ClearingFile(date, cutoff, runs.unclearedCharges(startOf(date), cutoff)).toCsv();
    }

    /**
     * Adds today's ordinary charges to a file, so that only its own records stand out.
     *
     * @param leftOut clearing ids that the file is missing on purpose
     */
    @Transactional(readOnly = true)
    public String addUnclearedCharges(String text, Set<String> leftOut) {
        ClearingFile file = ClearingFile.parse(text);
        Set<String> present = file.presentments().stream().map(Presentment::clearingId).collect(Collectors.toSet());
        List<Presentment> all = new ArrayList<>(file.presentments());
        runs.unclearedCharges(startOf(file.businessDate()), file.cutoff()).stream()
                .filter(charge -> !present.contains(charge.clearingId()) && !leftOut.contains(charge.clearingId()))
                .forEach(all::add);
        return new ClearingFile(file.businessDate(), file.cutoff(), all).toCsv();
    }

    private static Instant startOf(LocalDate date) {
        return date.atStartOfDay(ZoneOffset.UTC).toInstant();
    }

    private static String sha256(String text) {
        try {
            return HexFormat.of().formatHex(
                    MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
