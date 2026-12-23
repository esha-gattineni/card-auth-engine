package com.cardauth.engine.settlement;

import static com.cardauth.engine.settlement.SettlementLine.Type.CHARGE;
import static com.cardauth.engine.settlement.SettlementLine.Type.REFUND;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.cardauth.engine.error.ApiException;
import com.cardauth.engine.settlement.SettlementMatcher.Break;
import com.cardauth.engine.settlement.SettlementMatcher.Kind;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** Matching and file parsing. No database. */
class SettlementMatcherTest {

    static final SettlementLine A = new SettlementLine(CHARGE, "a", 1_000);
    static final SettlementLine B = new SettlementLine(CHARGE, "b", 2_000);
    static final SettlementLine R = new SettlementLine(REFUND, "r", 500);

    @Test
    void sameLinesInAnyOrderMatch() {
        var result = SettlementMatcher.match(List.of(R, B, A), List.of(A, B, R));
        assertThat(result.matched()).isEqualTo(3);
        assertThat(result.breaks()).isEmpty();
    }

    @Test
    void findsEachKindOfBreak() {
        SettlementLine wrongB = new SettlementLine(CHARGE, "b", 2_900);
        SettlementLine unknown = new SettlementLine(CHARGE, "x", 42);

        var result = SettlementMatcher.match(List.of(wrongB, R, R, unknown), List.of(A, B, R));

        assertThat(result.matched()).isEqualTo(1);
        assertThat(result.breaks()).containsExactlyInAnyOrder(
                new Break(Kind.AMOUNT_MISMATCH, CHARGE, "b", 2_900L, 2_000L),
                new Break(Kind.DUPLICATE_IN_FILE, REFUND, "r", 500L, null),
                new Break(Kind.MISSING_FROM_LEDGER, CHARGE, "x", 42L, null),
                new Break(Kind.MISSING_FROM_FILE, CHARGE, "a", null, 1_000L));
    }

    @Test
    void aChargeNeverMatchesARefundWithTheSameId() {
        var result = SettlementMatcher.match(List.of(new SettlementLine(REFUND, "a", 1_000)), List.of(A));
        assertThat(result.matched()).isZero();
        assertThat(result.breaks()).hasSize(2);
    }

    @Test
    void theBreaksExplainTheWholeDifferenceBetweenTheTotals() {
        List<SettlementLine> file = List.of(new SettlementLine(CHARGE, "b", 2_900), R, R,
                new SettlementLine(CHARGE, "x", 42));
        List<SettlementLine> ours = List.of(A, B, R);

        long explained = SettlementMatcher.match(file, ours).breaks().stream()
                .mapToLong(b -> {
                    long difference = (b.fileMinor() == null ? 0 : b.fileMinor()) - (b.ourMinor() == null ? 0 : b.ourMinor());
                    return b.type() == CHARGE ? difference : -difference;
                }).sum();

        assertThat(explained).isEqualTo(SettlementLine.total(file) - SettlementLine.total(ours));
    }

    @Test
    void aFileSurvivesWritingAndReading() {
        String text = "HEADER,2026-01-31,2026-01-31T18:00:00Z\ncharge,a,1000\nrefund,r,500\nTRAILER,2,500\n";
        SettlementFile file = SettlementFile.parse(text);
        assertThat(file.lines()).containsExactly(A, R);
        assertThat(file.toCsv()).isEqualTo(text);
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "",
        "HEADER,2026-01-31,2026-01-31T18:00:00Z\ncharge,a,1000",                       // cut short
        "HEADER,2026-01-31,2026-01-31T18:00:00Z\ncharge,a,1000\nTRAILER,2,1500",       // a line went missing
        "HEADER,2026-01-31,2026-01-31T18:00:00Z\ncharge,a,1000\nTRAILER,1,999",        // total is off
        "HEADER,2026-01-31,2026-01-31T18:00:00Z\ncharge,a,10.00\nTRAILER,1,1000",      // not cents
        "HEADER,2026-01-31,2026-01-31T18:00:00Z\ncharge,a,-5\nTRAILER,1,-5",
        "HEADER,2026-01-31,2026-01-31T18:00:00Z\ngift,a,5\nTRAILER,1,5",
        "HEADER,2026-01-31,2026-02-02T18:00:00Z\nTRAILER,0,0",                         // cutoff on another day
        "HEADER,yesterday,2026-01-31T18:00:00Z\nTRAILER,0,0"})
    void brokenFilesAreRejected(String text) {
        assertThatThrownBy(() -> SettlementFile.parse(text))
                .isInstanceOfSatisfying(ApiException.class,
                        e -> assertThat(e.code()).isEqualTo("invalid_settlement_file"));
    }
}
