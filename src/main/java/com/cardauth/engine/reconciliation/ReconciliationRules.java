package com.cardauth.engine.reconciliation;

import com.cardauth.engine.authorization.AuthStatus;
import com.cardauth.engine.money.Money;
import java.util.Optional;
import java.util.UUID;

/**
 * Decides whether a clearing record agrees with our books and, if not, which of the five cases
 * it is and why. Pure functions with no database access, so every case is easy to unit test.
 */
final class ReconciliationRules {

    /**
     * A clearing record next to everything we know about it.
     *
     * @param seenBefore          the same clearing id already came in this file or an earlier one
     * @param authorizationId     null if we have no such authorization
     * @param bookedMinor         what our books have charged for this clearing id (0 if nothing)
     */
    record Facts(Presentment presentment, boolean seenBefore, UUID authorizationId, AuthStatus status,
                 long approvedMinor, long bookedMinor, String currency) {
    }

    record Finding(DiscrepancyKind kind, String clearingId, String networkAuthId, UUID authorizationId,
                   Long approvedMinor, Long presentedMinor, long bookedMinor, String explanation) {
    }

    private ReconciliationRules() {
    }

    /** The first rule that applies wins, so one record is never reported twice. Empty if everything agrees. */
    static Optional<Finding> check(Facts f) {
        long presented = f.presentment().amountMinor();
        if (f.seenBefore()) {
            return found(DiscrepancyKind.DUPLICATE_PRESENTMENT, f, "The network already sent this clearing record. "
                    + "It must only be charged once, and our books have " + money(f.bookedMinor(), f) + " for it.");
        }
        if (f.authorizationId() == null) {
            return found(DiscrepancyKind.UNMATCHED_PRESENTMENT, f,
                    "The network wants " + money(presented, f) + " for a payment we have no record of approving.");
        }
        if (f.status() == AuthStatus.DECLINED) {
            return found(DiscrepancyKind.UNMATCHED_PRESENTMENT, f,
                    "The network wants " + money(presented, f) + " for a payment we declined.");
        }
        if (f.status() == AuthStatus.REVERSED) {
            return found(DiscrepancyKind.REVERSAL_CLEARING_CONFLICT, f, "This payment was cancelled and its hold "
                    + "released, but the network charged " + money(presented, f) + " anyway.");
        }
        if (f.bookedMinor() != presented) {
            return found(DiscrepancyKind.AMOUNT_MISMATCH, f, explainAmounts(f, presented));
        }
        // The same amount on both sides. It may be above the approval, like a restaurant tip, but then
        // our books already checked it against the tip limit when they charged it.
        return Optional.empty();
    }

    private static String explainAmounts(Facts f, long presented) {
        String network = "We approved " + money(f.approvedMinor(), f) + " and the network charged " + money(presented, f);
        if (presented > f.approvedMinor()) {
            network += ", which is " + money(presented - f.approvedMinor(), f) + " more";
        }
        return network + (f.bookedMinor() == 0
                ? ". Our books haven't recorded this charge."
                : ". Our books charged " + money(f.bookedMinor(), f) + ".");
    }

    static Finding chargeNeverCleared(String clearingId, String networkAuthId, UUID authorizationId,
                                      long approvedMinor, long bookedMinor, String currency) {
        return new Finding(DiscrepancyKind.MISSING_CLEARING, clearingId, networkAuthId, authorizationId, approvedMinor,
                null, bookedMinor, "Our books charged " + Money.of(bookedMinor, currency)
                        + " but the network never sent a clearing record for it.");
    }

    static Finding approvalNeverCleared(String networkAuthId, UUID authorizationId, long approvedMinor,
                                        int dueDays, String currency) {
        return new Finding(DiscrepancyKind.MISSING_CLEARING, null, networkAuthId, authorizationId, approvedMinor,
                null, 0, "We approved " + Money.of(approvedMinor, currency) + " more than " + dueDays
                        + " days ago and the money is still held, but the network never sent a clearing record.");
    }

    private static Optional<Finding> found(DiscrepancyKind kind, Facts f, String explanation) {
        boolean approved = f.authorizationId() != null && f.status() != AuthStatus.DECLINED;
        return Optional.of(new Finding(kind, f.presentment().clearingId(), f.presentment().networkAuthId(),
                f.authorizationId(), approved ? f.approvedMinor() : null,
                f.presentment().amountMinor(), f.bookedMinor(), explanation));
    }

    private static Money money(long cents, Facts f) {
        return Money.of(cents, f.currency());
    }
}
