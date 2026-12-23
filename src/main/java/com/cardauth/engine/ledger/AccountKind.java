package com.cardauth.engine.ledger;

/** Matches the {@code account_kind} enum in Postgres. */
public enum AccountKind {
    /** Money the company can still spend. */
    COMPANY_AVAILABLE("company_available"),
    /** Money set aside for approved swipes that haven't been charged yet. */
    COMPANY_HELD("company_held"),
    /** System account: where company top-ups come from. */
    FUNDING_SOURCE("funding_source"),
    /** System account: where captured money goes (pays merchants via the network). */
    NETWORK_SETTLEMENT("network_settlement"),
    /** System account: money the issuer fronted for stand-in approvals the company couldn't cover. */
    STAND_IN_EXPOSURE("stand_in_exposure"),
    /** System account: bank payments sent but not confirmed by the bank yet. */
    PAYMENTS_IN_TRANSIT("payments_in_transit"),
    /** System account: the outside world, where settled bank payments end up. */
    EXTERNAL_BANK("external_bank"),
    /** System account: temporary credits the issuer is fronting while disputes are decided. */
    DISPUTE_CREDITS("dispute_credits");

    private final String dbValue;

    AccountKind(String dbValue) {
        this.dbValue = dbValue;
    }

    public String dbValue() {
        return dbValue;
    }
}
