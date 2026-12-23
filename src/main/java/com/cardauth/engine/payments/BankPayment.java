package com.cardauth.engine.payments;

import java.time.OffsetDateTime;
import java.util.UUID;

/**
 * A bank transfer to a supplier.
 *
 * @param status        pending_approval, processing, settled, rejected or returned
 * @param needsApproval a second person has to approve it before any money moves
 * @param returnCode    the bank's reason when it sent the money back, e.g. R03
 */
public record BankPayment(
        UUID id,
        UUID companyId,
        UUID payeeId,
        String payeeName,
        String payeeAccountLast4,
        long amountMinor,
        String memo,
        String status,
        boolean needsApproval,
        String createdBy,
        String decidedBy,
        OffsetDateTime decidedAt,
        OffsetDateTime settleAfter,
        OffsetDateTime settledAt,
        String returnCode,
        OffsetDateTime returnedAt,
        OffsetDateTime createdAt) {
}
