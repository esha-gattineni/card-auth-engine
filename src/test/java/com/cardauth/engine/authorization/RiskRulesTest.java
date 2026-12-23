package com.cardauth.engine.authorization;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.cardauth.engine.authorization.AuthorizationRules.AgentContext;
import com.cardauth.engine.authorization.AuthorizationRules.AgentMandate;
import com.cardauth.engine.authorization.AuthorizationRules.CardState;
import com.cardauth.engine.authorization.AuthorizationRules.CardTestingVerdict;
import com.cardauth.engine.authorization.AuthorizationRules.Decision;
import com.cardauth.engine.authorization.AuthorizationRules.Lookups;
import com.cardauth.engine.authorization.AuthorizationRules.RuleCheck;
import com.cardauth.engine.authorization.AuthorizationRules.Swipe;
import com.cardauth.engine.authorization.AuthorizationRules.Usage;
import com.cardauth.engine.authorization.AuthorizationRules.VelocityLookup;
import com.cardauth.engine.card.CardControls;
import com.cardauth.engine.card.CardStatus;
import com.cardauth.engine.card.VelocityLimit;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;

/** Velocity limits, card testing and agent approvals, as pure rules. */
class RiskRulesTest {

    static final Swipe TEN_DOLLARS = new Swipe(1_000, "USD", "5812", "Cafe");

    static Decision run(CardControls controls, Swipe swipe, VelocityLookup velocity,
                        Supplier<CardTestingVerdict> testing, AgentContext agent) {
        return AuthorizationRules.evaluate(new CardState(CardStatus.ACTIVE, controls), swipe, "USD"::equals,
                new Lookups(() -> 0, () -> 1_000_000, velocity, testing, agent));
    }

    static CardControls velocity(VelocityLimit... limits) {
        return CardControls.NONE.withVelocity(List.of(limits));
    }

    @Test
    void velocityCountLimitDeclinesTheSwipeThatWouldPassIt() {
        CardControls fivePerTenMinutes = velocity(new VelocityLimit(10, 5, null));

        Decision fifth = run(fivePerTenMinutes, TEN_DOLLARS, w -> new Usage(4, 4_000), null, null);
        Decision sixth = run(fivePerTenMinutes, TEN_DOLLARS, w -> new Usage(5, 5_000), null, null);

        assertThat(fifth.approved()).isTrue();
        assertThat(fifth.checks()).anySatisfy(c -> assertThat(c.detail()).isEqualTo(
                "5 of 5 swipes in the last 10 minutes after this purchase"));
        assertThat(sixth.declineReason()).isEqualTo(DeclineReason.VELOCITY_LIMIT);
        assertThat(sixth.checks().get(sixth.checks().size() - 1).detail())
                .isEqualTo("5 approved swipes in the last 10 minutes; the limit is 5");
    }

    @Test
    void velocityAmountLimitCountsThisSwipe() {
        CardControls thousandADay = velocity(new VelocityLimit(1440, null, 100_000L));

        assertThat(run(thousandADay, TEN_DOLLARS, w -> new Usage(3, 99_000), null, null).approved()).isTrue();
        Decision over = run(thousandADay, TEN_DOLLARS, w -> new Usage(3, 99_001), null, null);
        assertThat(over.declineReason()).isEqualTo(DeclineReason.VELOCITY_LIMIT);
        assertThat(over.checks().get(over.checks().size() - 1).detail()).contains("1 day").contains("USD 1000.00");
    }

    @Test
    void eachWindowIsLookedUpSeparately() {
        CardControls two = velocity(new VelocityLimit(10, 3, null), new VelocityLimit(60, null, 5_000L));

        Decision d = run(two, TEN_DOLLARS, w -> w == 10 ? new Usage(1, 1_000) : new Usage(4, 4_500), null, null);

        assertThat(d.declineReason()).isEqualTo(DeclineReason.VELOCITY_LIMIT);
        assertThat(d.checks()).extracting(RuleCheck::passed).containsSubsequence(true, false);
    }

    @Test
    void velocityIsNotQueriedWhenAnEarlierRuleFails() {
        AtomicBoolean queried = new AtomicBoolean();
        CardControls controls = new CardControls(500L, null, null, null, List.of(new VelocityLimit(10, 1, null)));

        Decision d = run(controls, TEN_DOLLARS, w -> {
            queried.set(true);
            return Usage.NONE;
        }, null, null);

        assertThat(d.declineReason()).isEqualTo(DeclineReason.OVER_TRANSACTION_LIMIT);
        assertThat(queried).isFalse();
    }

    @Test
    void velocityLimitsAreValidated() {
        assertThatThrownBy(() -> new VelocityLimit(0, 1, null)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new VelocityLimit(10, null, null)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new VelocityLimit(10, 0, null)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> velocity(new VelocityLimit(1, 1, null), new VelocityLimit(2, 1, null),
                new VelocityLimit(3, 1, null), new VelocityLimit(4, 1, null), new VelocityLimit(5, 1, null),
                new VelocityLimit(6, 1, null))).isInstanceOf(IllegalArgumentException.class);
        assertThat(new VelocityLimit(60, 1, null).windowLabel()).isEqualTo("1 hour");
        assertThat(new VelocityLimit(2880, 1, null).windowLabel()).isEqualTo("2 days");
    }

    @Test
    void suspectedCardTestingDeclinesBeforeAnyCardRule() {
        Decision d = run(CardControls.NONE, new Swipe(50, "USD", "8398", "QuickDonate"), null,
                () -> new CardTestingVerdict(true, CardTestingVerdict.Scope.CARD, "6 tiny swipes"), null);

        assertThat(d.declineReason()).isEqualTo(DeclineReason.SUSPECTED_CARD_TESTING);
        assertThat(d.checks()).extracting(RuleCheck::rule)
                .containsExactly("card_active", "currency_supported", "card_testing");
    }

    @Test
    void aClearCardTestingCheckIsShownOnTheReceiptAndANullOneIsSkipped() {
        Decision clear = run(CardControls.NONE, TEN_DOLLARS, null, () -> CardTestingVerdict.clear("no sign"), null);
        Decision skipped = run(CardControls.NONE, TEN_DOLLARS, null, () -> null, null);

        assertThat(clear.checks()).extracting(RuleCheck::rule).contains("card_testing");
        assertThat(skipped.checks()).extracting(RuleCheck::rule).doesNotContain("card_testing");
    }

    static AgentContext agent(Long approvalAbove, String approvedBy) {
        AgentMandate mandate = new AgentMandate(null, null, null, false, false, approvalAbove);
        return new AgentContext(mandate, null, Instant.now(), () -> 0, () -> 0, approvedBy);
    }

    @Test
    void agentPurchasesOverTheThresholdNeedAPerson() {
        Swipe big = new Swipe(8_000, "USD", "5817", "Figma");
        Swipe small = new Swipe(3_000, "USD", "5817", "Figma");

        Decision unapproved = run(CardControls.NONE, big, null, null, agent(5_000L, null));
        Decision approved = run(CardControls.NONE, big, null, null, agent(5_000L, "Esha"));
        Decision underThreshold = run(CardControls.NONE, small, null, null, agent(5_000L, null));

        assertThat(unapproved.declineReason()).isEqualTo(DeclineReason.OUTSIDE_AGENT_MANDATE);
        assertThat(unapproved.checks().get(unapproved.checks().size() - 1).rule()).isEqualTo("agent_human_approval");
        assertThat(approved.approved()).isTrue();
        assertThat(approved.checks()).anySatisfy(c -> assertThat(c.detail()).startsWith("Approved by Esha"));
        assertThat(underThreshold.approved()).isTrue();
    }
}
