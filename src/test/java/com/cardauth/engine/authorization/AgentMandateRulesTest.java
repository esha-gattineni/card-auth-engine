package com.cardauth.engine.authorization;

import static org.assertj.core.api.Assertions.assertThat;

import com.cardauth.engine.authorization.AuthorizationRules.AgentContext;
import com.cardauth.engine.authorization.AuthorizationRules.AgentIntent;
import com.cardauth.engine.authorization.AuthorizationRules.AgentMandate;
import com.cardauth.engine.authorization.AuthorizationRules.CardState;
import com.cardauth.engine.authorization.AuthorizationRules.Decision;
import com.cardauth.engine.authorization.AuthorizationRules.RuleCheck;
import com.cardauth.engine.authorization.AuthorizationRules.Swipe;
import com.cardauth.engine.card.CardControls;
import com.cardauth.engine.card.CardStatus;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;

class AgentMandateRulesTest {

    static final Instant NOW = Instant.parse("2026-12-17T12:00:00Z");
    static final Swipe FIGMA = new Swipe(1_500, "USD", "5817", "Figma");
    static final AgentIntent OK = new AgentIntent("consistent", "A Figma seat for the design team");

    static AgentMandate mandate(Long budget, List<String> merchants, Instant expires, boolean singleUse,
                                boolean requireIntent) {
        return new AgentMandate(budget, merchants, expires, singleUse, requireIntent);
    }

    Decision run(AgentMandate mandate, AgentIntent intent, Swipe swipe, long approvedSoFar, long spentSoFar) {
        return AuthorizationRules.evaluate(new CardState(CardStatus.ACTIVE, CardControls.NONE), swipe,
                "USD"::equals, () -> 0, () -> 1_000_000,
                new AgentContext(mandate, intent, NOW, () -> approvedSoFar, () -> spentSoFar));
    }

    @Test
    void approvesAPurchaseInsideTheMandate() {
        Decision d = run(mandate(5_000L, List.of("figma"), NOW.plusSeconds(60), true, true), OK, FIGMA, 0, 0);

        assertThat(d.approved()).isTrue();
        assertThat(d.checks()).extracting(RuleCheck::rule).containsExactly(
                "card_active", "currency_supported", "agent_mandate_active", "agent_single_use",
                "agent_merchant_allowed", "agent_intent", "agent_budget", "sufficient_funds");
    }

    @Test
    void expiredMandateDeclines() {
        Decision d = run(mandate(null, null, NOW, false, false), null, FIGMA, 0, 0);

        assertThat(d.declineReason()).isEqualTo(DeclineReason.OUTSIDE_AGENT_MANDATE);
        assertThat(d.checks().getLast().rule()).isEqualTo("agent_mandate_active");
    }

    @Test
    void singleUseCardDeclinesTheSecondPurchase() {
        Decision d = run(mandate(null, null, null, true, false), null, FIGMA, 1, 1_500);

        assertThat(d.declineReason()).isEqualTo(DeclineReason.OUTSIDE_AGENT_MANDATE);
        assertThat(d.checks().getLast().rule()).isEqualTo("agent_single_use");
    }

    @Test
    void merchantMustBeOnTheListIgnoringCase() {
        AgentMandate m = mandate(null, List.of("  FIGMA "), null, false, false);

        assertThat(run(m, null, FIGMA, 0, 0).approved()).isTrue();
        Decision other = run(m, null, new Swipe(1_500, "USD", "5817", "Canva"), 0, 0);
        assertThat(other.declineReason()).isEqualTo(DeclineReason.OUTSIDE_AGENT_MANDATE);
        assertThat(other.checks().getLast().detail()).contains("Canva");
    }

    @Test
    void intentIsRequiredAndMustBeConsistent() {
        AgentMandate m = mandate(null, null, null, false, true);

        Decision none = run(m, null, FIGMA, 0, 0);
        assertThat(none.declineReason()).isEqualTo(DeclineReason.OUTSIDE_AGENT_MANDATE);
        assertThat(none.checks().getLast().detail()).contains("No verified purchase intent");

        Decision bad = run(m, new AgentIntent("inconsistent", "Concert tickets are not design software"), FIGMA, 0, 0);
        assertThat(bad.approved()).isFalse();
        assertThat(bad.checks().getLast().detail()).contains("inconsistent").contains("Concert tickets");

        assertThat(run(m, new AgentIntent("unclear", null), FIGMA, 0, 0).approved()).isFalse();
        assertThat(run(m, new AgentIntent("unavailable", "copilot down"), FIGMA, 0, 0).approved()).isFalse();
        assertThat(run(m, OK, FIGMA, 0, 0).approved()).isTrue();
    }

    @Test
    void budgetCoversEverythingSpentSoFar() {
        AgentMandate m = mandate(5_000L, null, null, false, false);

        assertThat(run(m, null, FIGMA, 2, 3_500).approved()).isTrue();   // 3,500 + 1,500 = 5,000
        Decision over = run(m, null, FIGMA, 2, 3_501);
        assertThat(over.declineReason()).isEqualTo(DeclineReason.OUTSIDE_AGENT_MANDATE);
        assertThat(over.checks().getLast().rule()).isEqualTo("agent_budget");
    }

    @Test
    void ordinaryCardsSkipEveryAgentRule() {
        Decision d = AuthorizationRules.evaluate(new CardState(CardStatus.ACTIVE, CardControls.NONE), FIGMA,
                "USD"::equals, () -> 0, () -> 10_000);

        assertThat(d.checks()).extracting(RuleCheck::rule).noneMatch(r -> r.startsWith("agent_"));
    }
}
