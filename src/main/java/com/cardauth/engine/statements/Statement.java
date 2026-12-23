package com.cardauth.engine.statements;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

/**
 * A company's month. Balances count available and held money together, so setting money aside
 * for a swipe doesn't show up; only money that really came in or went out does.
 *
 * @param month          e.g. 2026-01 (UTC)
 * @param firstMonth     the first month this company had any activity
 * @param linesTotal     how many lines the month has; {@code lines} holds the newest ones
 * @param matchesLedger  opening balance plus every line equals the closing balance, and for the
 *                       current month that is also exactly what the accounts hold right now
 */
public record Statement(
        UUID companyId,
        String companyName,
        String month,
        String firstMonth,
        String currency,
        long openingMinor,
        long moneyInMinor,
        long moneyOutMinor,
        long closingMinor,
        boolean matchesLedger,
        List<CategorySpend> cardSpend,
        int linesTotal,
        List<Line> lines) {

    /**
     * @param amountMinor  positive for money in, negative for money out
     * @param balanceMinor the balance right after this line
     */
    public record Line(OffsetDateTime at, String kind, String description, String detail,
                       long amountMinor, long balanceMinor) {
    }

    /** Final card charges by merchant category. */
    public record CategorySpend(String mcc, long amountMinor, int charges) {
    }
}
