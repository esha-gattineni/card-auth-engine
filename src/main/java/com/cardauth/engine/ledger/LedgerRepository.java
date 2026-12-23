package com.cardauth.engine.ledger;

import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/**
 * All SQL for the ledger. Balances are only ever changed by inserting
 * ledger entries; a Postgres trigger applies them and enforces the rules.
 */
@Repository
class LedgerRepository {

    private final JdbcClient jdbc;

    LedgerRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * Row-locks every account a transaction touches, always in the same order:
     * company "available" accounts first, then other company accounts, then system
     * accounts, ties broken by id. Every code path locks in this order, so two
     * requests can wait for each other but can never deadlock.
     */
    void lockAccounts(Collection<UUID> accountIds) {
        jdbc.sql("""
                        SELECT id FROM accounts
                         WHERE id IN (:ids)
                         ORDER BY (kind = 'company_available') DESC, (company_id IS NULL), id
                           FOR UPDATE
                        """)
                .param("ids", List.copyOf(new LinkedHashSet<>(accountIds)))
                .query((rs, row) -> rs.getObject("id", UUID.class))
                .list();
    }

    /** Locks a company's available account and returns its balance. Always the first lock. */
    Optional<Long> lockAvailableBalance(UUID companyId) {
        return jdbc.sql("""
                        SELECT balance_minor FROM accounts
                         WHERE company_id = :companyId AND kind = 'company_available'
                           FOR UPDATE
                        """)
                .param("companyId", companyId)
                .query((rs, row) -> rs.getLong("balance_minor"))
                .optional();
    }

    long availableBalance(UUID companyId) {
        return jdbc.sql("""
                        SELECT balance_minor FROM accounts
                         WHERE company_id = :companyId AND kind = 'company_available'
                        """)
                .param("companyId", companyId)
                .query((rs, row) -> rs.getLong("balance_minor"))
                .single();
    }

    UUID insert(LedgerTransaction txn) {
        UUID txnId = jdbc.sql("""
                        INSERT INTO ledger_transactions (kind, reference_id, description)
                        VALUES (:kind, :referenceId, :description)
                        RETURNING id
                        """)
                .param("kind", txn.kind().dbValue())
                .param("referenceId", txn.referenceId())
                .param("description", txn.description())
                .query((rs, row) -> rs.getObject("id", UUID.class))
                .single();

        for (LedgerEntry entry : txn.entries()) {
            jdbc.sql("""
                            INSERT INTO ledger_entries (transaction_id, account_id, amount_minor, currency)
                            VALUES (:txnId, :accountId, :amount, :currency)
                            """)
                    .param("txnId", txnId)
                    .param("accountId", entry.accountId())
                    .param("amount", entry.amountMinor())
                    .param("currency", txn.currency())
                    .update();
        }
        return txnId;
    }

    CompanyAccounts createCompanyAccounts(UUID companyId, String currency) {
        UUID available = insertAccount(companyId, AccountKind.COMPANY_AVAILABLE, currency);
        UUID held = insertAccount(companyId, AccountKind.COMPANY_HELD, currency);
        return new CompanyAccounts(companyId, available, held, currency);
    }

    Optional<CompanyAccounts> findCompanyAccounts(UUID companyId) {
        return jdbc.sql("""
                        SELECT av.id AS available_id, hd.id AS held_id, av.currency
                          FROM accounts av
                          JOIN accounts hd ON hd.company_id = av.company_id AND hd.kind = 'company_held'
                         WHERE av.company_id = :companyId AND av.kind = 'company_available'
                        """)
                .param("companyId", companyId)
                .query((rs, row) -> new CompanyAccounts(
                        companyId,
                        rs.getObject("available_id", UUID.class),
                        rs.getObject("held_id", UUID.class),
                        rs.getString("currency")))
                .optional();
    }

    UUID systemAccountId(AccountKind kind) {
        return jdbc.sql("""
                        SELECT id FROM accounts
                         WHERE company_id IS NULL AND kind = CAST(:kind AS account_kind)
                        """)
                .param("kind", kind.dbValue())
                .query((rs, row) -> rs.getObject("id", UUID.class))
                .optional()
                .orElseThrow(() -> new IllegalStateException(
                        "System account " + kind + " is missing. Did migration V2 run?"));
    }

    Optional<Balances> findBalances(UUID companyId) {
        return jdbc.sql("""
                        SELECT available_minor, held_minor, currency
                          FROM company_balances
                         WHERE company_id = :companyId
                        """)
                .param("companyId", companyId)
                .query((rs, row) -> new Balances(
                        rs.getLong("available_minor"),
                        rs.getLong("held_minor"),
                        rs.getString("currency")))
                .optional();
    }

    LedgerSummary summary() {
        return jdbc.sql("""
                        SELECT COALESCE(sum(balance_minor) FILTER (WHERE kind = 'funding_source'), 0)     AS funding,
                               COALESCE(sum(balance_minor) FILTER (WHERE kind = 'company_available'), 0)  AS available,
                               COALESCE(sum(balance_minor) FILTER (WHERE kind = 'company_held'), 0)       AS held,
                               COALESCE(sum(balance_minor) FILTER (WHERE kind = 'network_settlement'), 0) AS settlement,
                               COALESCE(sum(balance_minor) FILTER (WHERE kind = 'stand_in_exposure'), 0)  AS exposure,
                               COALESCE(sum(balance_minor) FILTER (WHERE kind = 'payments_in_transit'), 0) AS in_transit,
                               COALESCE(sum(balance_minor) FILTER (WHERE kind = 'external_bank'), 0)      AS external,
                               COALESCE(sum(balance_minor) FILTER (WHERE kind = 'dispute_credits'), 0)    AS dispute_credits
                          FROM accounts
                        """)
                .query((rs, row) -> new LedgerSummary(
                        rs.getLong("funding"),
                        rs.getLong("available"),
                        rs.getLong("held"),
                        rs.getLong("settlement"),
                        rs.getLong("exposure"),
                        rs.getLong("in_transit"),
                        rs.getLong("external"),
                        rs.getLong("dispute_credits")))
                .single();
    }

    LedgerHealth health() {
        return jdbc.sql("""
                        SELECT (SELECT COALESCE(sum(amount_minor), 0) FROM ledger_entries) = 0 AS balanced,
                               NOT EXISTS (SELECT 1 FROM accounts
                                            WHERE NOT allow_negative AND balance_minor < 0) AS no_overdrafts,
                               NOT EXISTS (SELECT 1 FROM accounts a
                                             LEFT JOIN (SELECT account_id, sum(amount_minor) AS s
                                                          FROM ledger_entries GROUP BY account_id) e
                                                    ON e.account_id = a.id
                                            WHERE a.balance_minor <> COALESCE(e.s, 0)) AS cached_match,
                               (SELECT count(*) FROM ledger_transactions) AS transactions
                        """)
                .query((rs, row) -> new LedgerHealth(
                        rs.getBoolean("balanced"),
                        rs.getBoolean("no_overdrafts"),
                        rs.getBoolean("cached_match"),
                        rs.getLong("transactions")))
                .single();
    }

    private UUID insertAccount(UUID companyId, AccountKind kind, String currency) {
        return jdbc.sql("""
                        INSERT INTO accounts (company_id, kind, currency)
                        VALUES (:companyId, CAST(:kind AS account_kind), :currency)
                        RETURNING id
                        """)
                .param("companyId", companyId)
                .param("kind", kind.dbValue())
                .param("currency", currency)
                .query((rs, row) -> rs.getObject("id", UUID.class))
                .single();
    }
}
