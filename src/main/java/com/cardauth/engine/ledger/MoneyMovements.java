package com.cardauth.engine.ledger;

import com.cardauth.engine.money.Money;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * Builds the ledger transaction for each business event.
 * Pure functions with no database access, so every money flow is easy to unit test.
 *
 * <pre>
 * Event      Out of                          Into
 * fund       funding source                  company available
 * hold       company available               company held
 * release    company held                    company available
 * capture    held (+ available for a tip)    network settlement
 * refund     network settlement              company available
 * correction company available               network settlement (or the other way round)
 * </pre>
 */
public final class MoneyMovements {

    private MoneyMovements() {
    }

    /** A company tops up its balance. */
    public static LedgerTransaction fund(UUID fundingSource, CompanyAccounts company, Money amount) {
        long cents = requirePositive(amount, company);
        return new LedgerTransaction(TransactionKind.FUNDING, company.companyId(), "Company top-up",
                company.currency(), List.of(
                        LedgerEntry.out(fundingSource, cents),
                        LedgerEntry.in(company.available(), cents)));
    }

    /** An approved swipe: set the money aside so it can't be spent twice. */
    public static LedgerTransaction hold(CompanyAccounts company, Money amount, UUID authorizationId) {
        long cents = requirePositive(amount, company);
        return new LedgerTransaction(TransactionKind.AUTH_HOLD, authorizationId, "Authorization hold",
                company.currency(), List.of(
                        LedgerEntry.out(company.available(), cents),
                        LedgerEntry.in(company.held(), cents)));
    }

    /**
     * A swipe the card network approved while our engine was down. We must honour it,
     * even if the company doesn't have the money: {@code coveredMinor} comes out of the
     * company's available balance and the rest is fronted from the stand-in exposure account.
     */
    public static LedgerTransaction standInHold(CompanyAccounts company, UUID standInExposure,
                                                Money amount, long coveredMinor, UUID authorizationId) {
        long cents = requirePositive(amount, company);
        if (coveredMinor < 0 || coveredMinor > cents) {
            throw new IllegalArgumentException("Covered part must be between 0 and " + cents + ", got " + coveredMinor);
        }
        long uncovered = cents - coveredMinor;
        List<LedgerEntry> entries = new ArrayList<>();
        if (coveredMinor > 0) {
            entries.add(LedgerEntry.out(company.available(), coveredMinor));
        }
        if (uncovered > 0) {
            entries.add(LedgerEntry.out(standInExposure, uncovered));
        }
        entries.add(LedgerEntry.in(company.held(), cents));
        return new LedgerTransaction(TransactionKind.AUTH_HOLD, authorizationId, "Stand-in hold (approved by the network)",
                company.currency(), entries);
    }

    /**
     * Releases a hold that was partly fronted: the fronted part goes back to the
     * exposure account first, only the rest returns to the company.
     */
    public static LedgerTransaction releaseHold(CompanyAccounts company, UUID standInExposure,
                                                Money amount, long toExposureMinor, UUID authorizationId) {
        long cents = requirePositive(amount, company);
        if (toExposureMinor < 0 || toExposureMinor > cents) {
            throw new IllegalArgumentException("Fronted part must be between 0 and " + cents + ", got " + toExposureMinor);
        }
        if (toExposureMinor == 0) {
            return releaseHold(company, amount, authorizationId);
        }
        long toCompany = cents - toExposureMinor;
        List<LedgerEntry> entries = new ArrayList<>();
        entries.add(LedgerEntry.out(company.held(), cents));
        entries.add(LedgerEntry.in(standInExposure, toExposureMinor));
        if (toCompany > 0) {
            entries.add(LedgerEntry.in(company.available(), toCompany));
        }
        return new LedgerTransaction(TransactionKind.HOLD_RELEASE, authorizationId, "Hold released (fronted part returned)",
                company.currency(), entries);
    }

    /** A hold that won't be charged (cancelled, expired, or leftover after a smaller final charge). */
    public static LedgerTransaction releaseHold(CompanyAccounts company, Money amount, UUID authorizationId) {
        long cents = requirePositive(amount, company);
        return new LedgerTransaction(TransactionKind.HOLD_RELEASE, authorizationId, "Hold released",
                company.currency(), List.of(
                        LedgerEntry.out(company.held(), cents),
                        LedgerEntry.in(company.available(), cents)));
    }

    /**
     * The final charge. {@code fromHold} comes out of the held money; {@code extra}
     * (e.g. a tip above the approved amount) comes out of available.
     */
    public static LedgerTransaction capture(CompanyAccounts company, UUID networkSettlement,
                                            Money fromHold, Money extra, UUID authorizationId) {
        long held = requireNotNegative(fromHold, company);
        long more = requireNotNegative(extra, company);
        long total = Math.addExact(held, more);
        if (total == 0) {
            throw new IllegalArgumentException("Capture amount must be positive");
        }
        List<LedgerEntry> entries = new ArrayList<>();
        if (held > 0) {
            entries.add(LedgerEntry.out(company.held(), held));
        }
        if (more > 0) {
            entries.add(LedgerEntry.out(company.available(), more));
        }
        entries.add(LedgerEntry.in(networkSettlement, total));
        return new LedgerTransaction(TransactionKind.CAPTURE, authorizationId, "Final charge",
                company.currency(), entries);
    }

    /** The merchant gives money back. */
    public static LedgerTransaction refund(CompanyAccounts company, UUID networkSettlement,
                                           Money amount, UUID authorizationId) {
        long cents = requirePositive(amount, company);
        return new LedgerTransaction(TransactionKind.REFUND, authorizationId, "Refund",
                company.currency(), List.of(
                        LedgerEntry.out(networkSettlement, cents),
                        LedgerEntry.in(company.available(), cents)));
    }

    /**
     * Fixes a charge that turned out wrong when compared with the network's clearing records.
     * The original charge stays in the ledger; this adds the difference on top.
     *
     * @param change positive to charge the company more, negative to give money back
     */
    public static LedgerTransaction clearingCorrection(CompanyAccounts company, UUID networkSettlement,
                                                       Money change, UUID authorizationId) {
        requireCurrency(change, company);
        long cents = change.minorUnits();
        if (cents == 0) {
            throw new IllegalArgumentException("A correction can't be zero");
        }
        return new LedgerTransaction(TransactionKind.CLEARING_CORRECTION, authorizationId, "Clearing correction",
                company.currency(), List.of(
                        new LedgerEntry(company.available(), -cents),
                        new LedgerEntry(networkSettlement, cents)));
    }

    private static long requirePositive(Money amount, CompanyAccounts company) {
        requireCurrency(amount, company);
        if (!amount.isPositive()) {
            throw new IllegalArgumentException("Amount must be positive, got " + amount);
        }
        return amount.minorUnits();
    }

    private static long requireNotNegative(Money amount, CompanyAccounts company) {
        requireCurrency(amount, company);
        if (amount.isNegative()) {
            throw new IllegalArgumentException("Amount can't be negative, got " + amount);
        }
        return amount.minorUnits();
    }

    private static void requireCurrency(Money amount, CompanyAccounts company) {
        if (!amount.currency().getCurrencyCode().equals(company.currency())) {
            throw new IllegalArgumentException("Amount is in " + amount.currency()
                    + " but the company's accounts are in " + company.currency());
        }
    }
}
