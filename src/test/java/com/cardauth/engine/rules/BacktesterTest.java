package com.cardauth.engine.rules;

import static org.assertj.core.api.Assertions.assertThat;

import com.cardauth.engine.authorization.DeclineReason;
import com.cardauth.engine.card.CardControls;
import com.cardauth.engine.card.VelocityLimit;
import com.cardauth.engine.rules.Backtester.PastSwipe;
import com.cardauth.engine.rules.Backtester.Report;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class BacktesterTest {

    static final Instant START = Instant.parse("2026-11-03T10:00:00Z");

    static PastSwipe approved(int minutes, long cents, String mcc) {
        return new PastSwipe(UUID.randomUUID(), START.plus(Duration.ofMinutes(minutes)), cents, "USD", mcc,
                "Shop", true, null, true);
    }

    static PastSwipe declined(int minutes, long cents, DeclineReason reason) {
        return new PastSwipe(UUID.randomUUID(), START.plus(Duration.ofMinutes(minutes)), cents, "USD", "5812",
                "Shop", false, reason, true);
    }

    static Report run(CardControls draft, List<PastSwipe> history) {
        return Backtester.run(draft, history, START, START.plus(Duration.ofDays(1)));
    }

    @Test
    void sameRulesChangeNothing() {
        Report r = run(CardControls.NONE, List.of(approved(0, 1_000, "5812"), approved(5, 2_000, "5812")));

        assertThat(r.swipes()).isEqualTo(2);
        assertThat(r.newlyDeclined()).isZero();
        assertThat(r.newlyApproved()).isZero();
        assertThat(r.draft().approvedMinor()).isEqualTo(3_000);
    }

    @Test
    void aTighterMonthlyLimitDeclinesTheSwipesThatWouldPassIt() {
        CardControls draft = new CardControls(null, 2_500L, null, null);

        Report r = run(draft, List.of(approved(0, 1_000, "5812"), approved(1, 1_000, "5812"),
                approved(2, 1_000, "5812"), approved(3, 500, "5812")));

        // 1,000 + 1,000 fit; the third would make 3,000; the fourth (500) still fits after it was dropped
        assertThat(r.newlyDeclined()).isEqualTo(1);
        assertThat(r.newlyDeclinedMinor()).isEqualTo(1_000);
        assertThat(r.changes().get(0).nowDeclineReason()).isEqualTo(DeclineReason.OVER_MONTHLY_LIMIT);
        assertThat(r.draftDeclinesByReason()).containsEntry(DeclineReason.OVER_MONTHLY_LIMIT, 1);
    }

    @Test
    void historyBeforeTheWindowFillsTheTotalsButIsNotReplayed() {
        CardControls draft = new CardControls(null, 2_500L, null, null);
        PastSwipe seed = new PastSwipe(UUID.randomUUID(), START.minus(Duration.ofHours(1)), 2_000, "USD", "5812",
                "Shop", true, null, false);

        Report r = run(draft, List.of(seed, approved(0, 1_000, "5812")));

        assertThat(r.swipes()).isEqualTo(1);
        assertThat(r.newlyDeclined()).isEqualTo(1);
    }

    @Test
    void velocityIsReplayedFromWhatTheDraftApproved() {
        CardControls threePerTenMinutes = CardControls.NONE.withVelocity(List.of(new VelocityLimit(10, 3, null)));
        List<PastSwipe> burst = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            burst.add(approved(i, 100, "5999"));
        }
        burst.add(approved(30, 100, "5999")); // window has moved on

        Report r = run(threePerTenMinutes, burst);

        assertThat(r.newlyDeclined()).isEqualTo(2);
        assertThat(r.draft().approved()).isEqualTo(4);
        assertThat(r.changes()).allSatisfy(c -> assertThat(c.nowDeclineReason()).isEqualTo(DeclineReason.VELOCITY_LIMIT));
    }

    @Test
    void loosenedRulesShowWhatTheyWouldLetThrough() {
        CardControls noLimits = CardControls.NONE;

        Report r = run(noLimits, List.of(declined(0, 50_000, DeclineReason.OVER_TRANSACTION_LIMIT),
                declined(1, 50_000, DeclineReason.CARD_FROZEN),
                declined(2, 50_000, DeclineReason.INSUFFICIENT_FUNDS)));

        assertThat(r.newlyApproved()).isEqualTo(1);
        assertThat(r.newlyApprovedMinor()).isEqualTo(50_000);
        assertThat(r.draftDeclinesByReason())
                .containsEntry(DeclineReason.CARD_FROZEN, 1)
                .containsEntry(DeclineReason.INSUFFICIENT_FUNDS, 1);
    }
}
