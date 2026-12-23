package com.cardauth.engine.reconciliation;

import com.fasterxml.jackson.annotation.JsonValue;

/** The five ways the network's clearing records and our books can disagree. */
public enum DiscrepancyKind {
    /** We approved (or charged) a payment, but the network never sent a clearing record for it. */
    MISSING_CLEARING,
    /** The network sent a clearing record for a payment we never approved. */
    UNMATCHED_PRESENTMENT,
    /** The network sent the same clearing record more than once. */
    DUPLICATE_PRESENTMENT,
    /** The amounts don't agree: more than we approved, or not what our books charged. */
    AMOUNT_MISMATCH,
    /** The payment was cancelled, and then charged anyway. */
    REVERSAL_CLEARING_CONFLICT;

    @JsonValue
    public String dbValue() {
        return name().toLowerCase();
    }

    static DiscrepancyKind fromDb(String value) {
        return valueOf(value.toUpperCase());
    }
}
