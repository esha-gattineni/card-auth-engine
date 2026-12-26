package com.cardauth.engine.reconciliation;

import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

/** One clearing file compared with our books. {@code discrepancies} is null in lists of runs. */
public record ReconciliationRun(
        UUID id,
        LocalDate businessDate,
        OffsetDateTime cutoff,
        int presentments,
        long presentedMinor,
        int matched,
        int openDiscrepancies,
        OffsetDateTime createdAt,
        List<Discrepancy> discrepancies) {

    /**
     * Something the two sides disagree on.
     *
     * @param merchantName         the shop, or null for a payment we never saw
     * @param canCorrectBooks      whether our books could be brought in line with a new ledger entry
     * @param booksAction          none, hold_released, charge_recorded or charge_corrected
     * @param ledgerTransactionIds the entries the resolution added, empty if it only left a note
     */
    public record Discrepancy(
            UUID id,
            UUID runId,
            DiscrepancyKind kind,
            String clearingId,
            String networkAuthId,
            UUID authorizationId,
            String merchantName,
            Long approvedMinor,
            Long presentedMinor,
            long bookedMinor,
            String explanation,
            boolean canCorrectBooks,
            String resolvedBy,
            String resolutionNote,
            OffsetDateTime resolvedAt,
            String booksAction,
            Long correctionMinor,
            List<UUID> ledgerTransactionIds) {

        boolean isResolved() {
            return resolvedAt != null;
        }
    }

    ReconciliationRun with(List<Discrepancy> details) {
        return new ReconciliationRun(id, businessDate, cutoff, presentments, presentedMinor, matched,
                openDiscrepancies, createdAt, details);
    }
}
