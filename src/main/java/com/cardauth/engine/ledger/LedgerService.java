package com.cardauth.engine.ledger;

import java.util.Optional;
import java.util.UUID;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * The only way the rest of the app moves money.
 *
 * <p>Methods join the caller's database transaction if there is one. So when the
 * authorization code later writes a swipe and its hold, both commit or neither does.
 */
@Service
public class LedgerService {

    private final LedgerRepository repository;

    public LedgerService(LedgerRepository repository) {
        this.repository = repository;
    }

    /**
     * Records a money movement.
     *
     * @return the new ledger transaction's id
     * @throws InsufficientFundsException if an account would drop below zero
     */
    @Transactional
    public UUID post(LedgerTransaction txn) {
        try {
            repository.lockAccounts(txn.entries().stream().map(LedgerEntry::accountId).toList());
            return repository.insert(txn);
        } catch (DataIntegrityViolationException e) {
            if (isOverdraft(e)) {
                throw new InsufficientFundsException();
            }
            throw e;
        }
    }

    @Transactional
    public CompanyAccounts openCompanyAccounts(UUID companyId, String currency) {
        return repository.createCompanyAccounts(companyId, currency);
    }

    @Transactional(readOnly = true)
    public Optional<CompanyAccounts> companyAccounts(UUID companyId) {
        return repository.findCompanyAccounts(companyId);
    }

    /**
     * Locks the company's available account until the current transaction ends and
     * returns its balance. Call this before deciding to spend, so nobody else can
     * spend the same money in between.
     */
    @Transactional
    public long lockAvailableBalance(UUID companyId) {
        return repository.lockAvailableBalance(companyId)
                .orElseThrow(() -> new IllegalStateException("Company " + companyId + " has no accounts"));
    }

    @Transactional(readOnly = true)
    public long availableBalance(UUID companyId) {
        return repository.availableBalance(companyId);
    }

    @Transactional(readOnly = true)
    public Optional<Balances> balances(UUID companyId) {
        return repository.findBalances(companyId);
    }

    @Transactional(readOnly = true)
    public LedgerSummary summary() {
        return repository.summary();
    }

    /** Full scan of the ledger. Fine for a demo; at scale you'd run this as a nightly job. */
    @Transactional(readOnly = true)
    public LedgerHealth health() {
        return repository.health();
    }

    @Transactional(readOnly = true)
    public UUID fundingSource() {
        return repository.systemAccountId(AccountKind.FUNDING_SOURCE);
    }

    @Transactional(readOnly = true)
    public UUID standInExposure() {
        return repository.systemAccountId(AccountKind.STAND_IN_EXPOSURE);
    }

    @Transactional(readOnly = true)
    public UUID networkSettlement() {
        return repository.systemAccountId(AccountKind.NETWORK_SETTLEMENT);
    }

    @Transactional(readOnly = true)
    public UUID paymentsInTransit() {
        return repository.systemAccountId(AccountKind.PAYMENTS_IN_TRANSIT);
    }

    @Transactional(readOnly = true)
    public UUID externalBank() {
        return repository.systemAccountId(AccountKind.EXTERNAL_BANK);
    }

    @Transactional(readOnly = true)
    public UUID disputeCredits() {
        return repository.systemAccountId(AccountKind.DISPUTE_CREDITS);
    }

    private static boolean isOverdraft(DataIntegrityViolationException e) {
        String message = e.getMostSpecificCause().getMessage();
        return message != null && message.contains("no_overdraft");
    }
}
