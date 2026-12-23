package com.cardauth.engine.settlement;

import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

/** One file compared with our books. Totals are charges minus refunds and chargebacks. */
public record SettlementRun(
        UUID id,
        LocalDate businessDate,
        OffsetDateTime cutoff,
        int fileLines,
        long fileTotalMinor,
        int ourLines,
        long ourTotalMinor,
        int matched,
        int openBreaks,
        OffsetDateTime createdAt,
        List<SettlementBreak> breaks) {

    /**
     * @param kind      missing_from_file, missing_from_ledger, amount_mismatch or duplicate_in_file
     * @param fileMinor what the network says, or null if it isn't in the file
     * @param ourMinor  what we recorded, or null if we have no such line
     */
    public record SettlementBreak(
            UUID id,
            String kind,
            String lineType,
            String networkId,
            Long fileMinor,
            Long ourMinor,
            String resolvedBy,
            String resolution,
            OffsetDateTime resolvedAt) {
    }

    SettlementRun with(List<SettlementBreak> details) {
        return new SettlementRun(id, businessDate, cutoff, fileLines, fileTotalMinor, ourLines, ourTotalMinor,
                matched, openBreaks, createdAt, details);
    }
}
