package com.cardauth.engine.company;

import com.cardauth.engine.error.NotFoundException;
import com.cardauth.engine.events.LiveEvents;
import com.cardauth.engine.ledger.Balances;
import com.cardauth.engine.ledger.CompanyAccounts;
import com.cardauth.engine.ledger.LedgerService;
import com.cardauth.engine.ledger.MoneyMovements;
import com.cardauth.engine.money.Money;
import com.cardauth.engine.security.CompanyOwned;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class CompanyService {

    static final String CURRENCY = "USD"; // one currency for now (see docs/decisions.md)

    /** Sent to the dashboard when a company is topped up. */
    public record FundingEvent(UUID companyId, String companyName, long amountMinor, long availableAfterMinor)
            implements CompanyOwned {
    }

    /** A company with its balances, for the dashboard's company list. */
    public record CompanySummary(
            UUID id, String name, long availableMinor, long heldMinor, String currency, OffsetDateTime createdAt) {
    }

    private final JdbcClient jdbc;
    private final LedgerService ledger;
    private final LiveEvents events;

    public CompanyService(JdbcClient jdbc, LedgerService ledger, LiveEvents events) {
        this.jdbc = jdbc;
        this.ledger = ledger;
        this.events = events;
    }

    /** Creates the company and its two ledger accounts in one transaction. */
    @Transactional
    public Company create(String name) {
        Company company = jdbc.sql("""
                        INSERT INTO companies (name) VALUES (:name)
                        RETURNING id, name, created_at
                        """)
                .param("name", name.strip())
                .query((rs, row) -> new Company(
                        rs.getObject("id", UUID.class),
                        rs.getString("name"),
                        rs.getObject("created_at", OffsetDateTime.class)))
                .single();
        ledger.openCompanyAccounts(company.id(), CURRENCY);
        return company;
    }

    /** Tops up a company's available balance through the ledger. */
    @Transactional
    public Balances fund(UUID companyId, long amountMinor) {
        CompanyAccounts accounts = ledger.companyAccounts(companyId)
                .orElseThrow(() -> new NotFoundException("company", companyId));
        ledger.post(MoneyMovements.fund(ledger.fundingSource(), accounts, Money.of(amountMinor, CURRENCY)));
        Balances after = balance(companyId);
        String name = jdbc.sql("SELECT name FROM companies WHERE id = :id").param("id", companyId)
                .query((rs, row) -> rs.getString("name")).single();
        events.publishAfterCommit("funding", new FundingEvent(companyId, name, amountMinor, after.availableMinor()));
        return after;
    }

    @Transactional(readOnly = true)
    public Balances balance(UUID companyId) {
        return ledger.balances(companyId)
                .orElseThrow(() -> new NotFoundException("company", companyId));
    }

    @Transactional(readOnly = true)
    public List<CompanySummary> list() {
        return jdbc.sql("""
                        SELECT co.id, co.name, b.available_minor, b.held_minor, b.currency, co.created_at
                          FROM companies co
                          JOIN company_balances b ON b.company_id = co.id
                         ORDER BY co.created_at, co.name
                        """)
                .query((rs, row) -> new CompanySummary(
                        rs.getObject("id", UUID.class),
                        rs.getString("name"),
                        rs.getLong("available_minor"),
                        rs.getLong("held_minor"),
                        rs.getString("currency"),
                        rs.getObject("created_at", OffsetDateTime.class)))
                .list();
    }
}
