package com.cardauth.engine.ledger;

/** Matches the {@code ledger_transactions.kind} check constraint in Postgres. */
public enum TransactionKind {
    FUNDING("funding"),
    AUTH_HOLD("auth_hold"),
    HOLD_RELEASE("hold_release"),
    CAPTURE("capture"),
    REFUND("refund"),
    PAYMENT("payment"),
    PAYMENT_SETTLED("payment_settled"),
    PAYMENT_RETURNED("payment_returned"),
    DISPUTE_CREDIT("dispute_credit"),
    DISPUTE_WON("dispute_won"),
    DISPUTE_LOST("dispute_lost");

    private final String dbValue;

    TransactionKind(String dbValue) {
        this.dbValue = dbValue;
    }

    public String dbValue() {
        return dbValue;
    }
}
