package com.cardauth.engine.ledger;

import static com.cardauth.engine.money.Money.usd;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.cardauth.engine.money.Money;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class MoneyMovementsTest {

    final UUID fundingSource = UUID.randomUUID();
    final UUID settlement = UUID.randomUUID();
    final UUID authId = UUID.randomUUID();
    final CompanyAccounts acme = new CompanyAccounts(
            UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), "USD");

    @Test
    void fundMovesMoneyFromFundingSourceToAvailable() {
        LedgerTransaction txn = MoneyMovements.fund(fundingSource, acme, usd(100_000));

        assertThat(txn.kind()).isEqualTo(TransactionKind.FUNDING);
        assertThat(txn.referenceId()).isEqualTo(acme.companyId());
        assertThat(txn.entries()).containsExactly(
                new LedgerEntry(fundingSource, -100_000),
                new LedgerEntry(acme.available(), 100_000));
    }

    @Test
    void holdMovesMoneyFromAvailableToHeld() {
        LedgerTransaction txn = MoneyMovements.hold(acme, usd(5_000), authId);

        assertThat(txn.kind()).isEqualTo(TransactionKind.AUTH_HOLD);
        assertThat(txn.referenceId()).isEqualTo(authId);
        assertThat(txn.entries()).containsExactly(
                new LedgerEntry(acme.available(), -5_000),
                new LedgerEntry(acme.held(), 5_000));
    }

    @Test
    void releaseMovesMoneyBackToAvailable() {
        LedgerTransaction txn = MoneyMovements.releaseHold(acme, usd(5_000), authId);

        assertThat(txn.entries()).containsExactly(
                new LedgerEntry(acme.held(), -5_000),
                new LedgerEntry(acme.available(), 5_000));
    }

    @Test
    void captureWithTipTakesTheExtraFromAvailable() {
        // Approved $50, final charge $60
        LedgerTransaction txn = MoneyMovements.capture(acme, settlement, usd(5_000), usd(1_000), authId);

        assertThat(txn.entries()).containsExactly(
                new LedgerEntry(acme.held(), -5_000),
                new LedgerEntry(acme.available(), -1_000),
                new LedgerEntry(settlement, 6_000));
    }

    @Test
    void captureWithoutTipOnlyTouchesHeld() {
        LedgerTransaction txn = MoneyMovements.capture(acme, settlement, usd(5_000), usd(0), authId);

        assertThat(txn.entries()).containsExactly(
                new LedgerEntry(acme.held(), -5_000),
                new LedgerEntry(settlement, 5_000));
    }

    @Test
    void aClearingCorrectionGoesEitherWayButIsNeverZero() {
        assertThat(MoneyMovements.clearingCorrection(acme, settlement, usd(600), authId).entries()).containsExactly(
                new LedgerEntry(acme.available(), -600), new LedgerEntry(settlement, 600));
        assertThat(MoneyMovements.clearingCorrection(acme, settlement, usd(-600), authId).entries()).containsExactly(
                new LedgerEntry(acme.available(), 600), new LedgerEntry(settlement, -600));
        assertThatThrownBy(() -> MoneyMovements.clearingCorrection(acme, settlement, usd(0), authId))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void refundReturnsMoneyToAvailable() {
        LedgerTransaction txn = MoneyMovements.refund(acme, settlement, usd(2_000), authId);

        assertThat(txn.entries()).containsExactly(
                new LedgerEntry(settlement, -2_000),
                new LedgerEntry(acme.available(), 2_000));
    }

    @Test
    void standInHoldFrontsWhatTheCompanyCantCover() {
        UUID exposure = UUID.randomUUID();

        // $100 approved by the network; the company only had $40
        LedgerTransaction txn = MoneyMovements.standInHold(acme, exposure, usd(10_000), 4_000, authId);

        assertThat(txn.kind()).isEqualTo(TransactionKind.AUTH_HOLD);
        assertThat(txn.entries()).containsExactly(
                new LedgerEntry(acme.available(), -4_000),
                new LedgerEntry(exposure, -6_000),
                new LedgerEntry(acme.held(), 10_000));
    }

    @Test
    void fullyCoveredStandInHoldIsAnOrdinaryHold() {
        UUID exposure = UUID.randomUUID();

        LedgerTransaction txn = MoneyMovements.standInHold(acme, exposure, usd(2_000), 2_000, authId);

        assertThat(txn.entries()).containsExactly(
                new LedgerEntry(acme.available(), -2_000),
                new LedgerEntry(acme.held(), 2_000));
    }

    @Test
    void releaseGivesFrontedMoneyBackToExposureFirst() {
        UUID exposure = UUID.randomUUID();

        LedgerTransaction txn = MoneyMovements.releaseHold(acme, exposure, usd(10_000), 6_000, authId);

        assertThat(txn.kind()).isEqualTo(TransactionKind.HOLD_RELEASE);
        assertThat(txn.entries()).containsExactly(
                new LedgerEntry(acme.held(), -10_000),
                new LedgerEntry(exposure, 6_000),
                new LedgerEntry(acme.available(), 4_000));
    }

    @Test
    void coveredPartMustFitTheAmount() {
        UUID exposure = UUID.randomUUID();

        assertThatThrownBy(() -> MoneyMovements.standInHold(acme, exposure, usd(1_000), 1_001, authId))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> MoneyMovements.releaseHold(acme, exposure, usd(1_000), -1, authId))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void rejectsZeroOrNegativeAmounts() {
        assertThatThrownBy(() -> MoneyMovements.hold(acme, usd(0), authId))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> MoneyMovements.fund(fundingSource, acme, usd(-1)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> MoneyMovements.capture(acme, settlement, usd(0), usd(0), authId))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void rejectsTheWrongCurrency() {
        assertThatThrownBy(() -> MoneyMovements.hold(acme, Money.of(500, "EUR"), authId))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("EUR");
    }

    @Test
    void ledgerTransactionMustBalance() {
        UUID a = UUID.randomUUID();
        UUID b = UUID.randomUUID();

        assertThatThrownBy(() -> new LedgerTransaction(TransactionKind.FUNDING, null, "broken", "USD",
                List.of(new LedgerEntry(a, -100), new LedgerEntry(b, 99))))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("unbalanced");
    }

    @Test
    void ledgerTransactionNeedsTwoEntries() {
        UUID a = UUID.randomUUID();

        assertThatThrownBy(() -> new LedgerTransaction(TransactionKind.FUNDING, null, "lonely", "USD",
                List.of(new LedgerEntry(a, 100))))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void zeroEntriesAreRejected() {
        assertThatThrownBy(() -> new LedgerEntry(UUID.randomUUID(), 0))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
