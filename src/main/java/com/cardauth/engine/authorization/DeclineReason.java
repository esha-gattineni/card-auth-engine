package com.cardauth.engine.authorization;

import com.fasterxml.jackson.annotation.JsonValue;

/** Matches the {@code decline_reason} check constraint in Postgres. */
public enum DeclineReason {
    CARD_FROZEN,
    CARD_CLOSED,
    CURRENCY_NOT_SUPPORTED,
    MERCHANT_CATEGORY_BLOCKED,
    OVER_TRANSACTION_LIMIT,
    OVER_MONTHLY_LIMIT,
    /** Too many approved swipes, or too much money, in a rolling window. */
    VELOCITY_LIMIT,
    /** A burst of tiny swipes that looks like someone testing stolen card numbers. */
    SUSPECTED_CARD_TESTING,
    INSUFFICIENT_FUNDS,
    /** Declined by the card network's backup rules while our engine was down. */
    STAND_IN_DECLINED,
    /** No longer used. Kept so decisions from when agent cards existed can still be read. */
    OUTSIDE_AGENT_MANDATE;

    @JsonValue
    public String dbValue() {
        return name().toLowerCase();
    }

    public static DeclineReason fromDb(String value) {
        return value == null ? null : valueOf(value.toUpperCase());
    }
}
