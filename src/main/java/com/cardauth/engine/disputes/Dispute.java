package com.cardauth.engine.disputes;

import java.time.OffsetDateTime;
import java.util.UUID;

/**
 * A charge a cardholder is contesting.
 *
 * @param status           waiting_for_merchant, under_review, won or lost (from the company's side)
 * @param unrecoveredMinor when lost: the part of the temporary credit the company had already spent
 */
public record Dispute(
        UUID id,
        UUID authorizationId,
        UUID companyId,
        String merchantName,
        String cardLast4,
        String cardholderName,
        long amountMinor,
        String reason,
        String note,
        String status,
        String merchantEvidence,
        OffsetDateTime respondBy,
        String resolution,
        long unrecoveredMinor,
        OffsetDateTime resolvedAt,
        OffsetDateTime createdAt) {

    boolean isOpen() {
        return resolvedAt == null;
    }
}
