package com.cardauth.engine.security;

import com.fasterxml.jackson.annotation.JsonValue;

public enum Role {
    /** The bank's own staff: every company, plus the demo controls and reconciliation. */
    ISSUER_ADMIN,
    /** Runs one company's cards and money. */
    FINANCE_ADMIN,
    /** The card network's systems, signed in with an API key. */
    NETWORK;

    @JsonValue
    public String dbValue() {
        return name().toLowerCase();
    }

    static Role fromDb(String value) {
        return valueOf(value.toUpperCase());
    }
}
