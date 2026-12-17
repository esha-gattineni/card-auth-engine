package com.cardauth.engine.authorization;

import com.cardauth.engine.card.CardControls;
import com.cardauth.engine.card.CardStatus;
import com.cardauth.engine.card.VelocityLimit;
import com.cardauth.engine.money.Money;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.function.LongSupplier;
import java.util.function.Predicate;
import java.util.function.Supplier;

/**
 * Decides approve or decline. Pure logic: no database, no clock, so every rule is easy to test.
 *
 * <p>Rules run cheapest first and stop at the first failure. Every rule that ran is
 * recorded, which powers the dashboard's "why was this declined?" view.
 *
 * <p>The expensive inputs are suppliers, so they're only fetched if they're needed:
 * the card-testing signal, this month's spend and the velocity windows (queries), and the
 * available balance (a row lock). A swipe that fails an earlier rule never locks the
 * company's account.
 */
public final class AuthorizationRules {

    private AuthorizationRules() {
    }

    public record Swipe(long amountMinor, String currency, String mcc, String merchantName) {

        public Swipe(long amountMinor, String currency, String mcc) {
            this(amountMinor, currency, mcc, null);
        }
    }

    /**
     * What a human allowed an AI agent to do with its card. Per-purchase and category limits
     * live in the card's normal controls; these are the agent-only rules.
     *
     * @param budgetMinor       total the agent may ever spend on this card, or null
     * @param allowedMerchants  merchant names (case-insensitive), or null for any
     * @param expiresAt         after this the card declines, or null
     * @param singleUse         declines after the first approved purchase
     * @param requireIntent     every swipe needs a "consistent" verdict from the copilot
     * @param approvalAboveMinor purchases above this need a person's approval, or null
     */
    public record AgentMandate(Long budgetMinor, List<String> allowedMerchants, Instant expiresAt,
                               boolean singleUse, boolean requireIntent, Long approvalAboveMinor) {

        public AgentMandate {
            allowedMerchants = allowedMerchants == null ? null : List.copyOf(allowedMerchants);
        }

        public AgentMandate(Long budgetMinor, List<String> allowedMerchants, Instant expiresAt,
                            boolean singleUse, boolean requireIntent) {
            this(budgetMinor, allowedMerchants, expiresAt, singleUse, requireIntent, null);
        }

        public boolean needsApproval(long amountMinor) {
            return approvalAboveMinor != null && amountMinor > approvalAboveMinor;
        }
    }

    /** The copilot's judgement of this purchase against the mandate's purpose. */
    public record AgentIntent(String verdict, String reason) {

        public boolean consistent() {
            return "consistent".equals(verdict);
        }
    }

    /**
     * Everything the agent rules need. The two suppliers are only queried when a rule needs them.
     *
     * @param intent       null when the swipe didn't come through the agent purchase API
     * @param approvedSoFar approved swipes on this card before this one
     * @param spentSoFar    held plus captured on this card, all time
     * @param approvedBy    who approved this purchase, when the mandate asked for a person's approval
     */
    public record AgentContext(AgentMandate mandate, AgentIntent intent, Instant now,
                               LongSupplier approvedSoFar, LongSupplier spentSoFar, String approvedBy) {

        public AgentContext(AgentMandate mandate, AgentIntent intent, Instant now,
                            LongSupplier approvedSoFar, LongSupplier spentSoFar) {
            this(mandate, intent, now, approvedSoFar, spentSoFar, null);
        }
    }

    /** Approved swipes on the card in a rolling window, and their total. */
    public record Usage(long count, long amountMinor) {

        public static final Usage NONE = new Usage(0, 0);
    }

    /** Looks up approved usage on the card over the last {@code windowMinutes}. */
    @FunctionalInterface
    public interface VelocityLookup {

        VelocityLookup NONE = window -> Usage.NONE;

        Usage usage(int windowMinutes);
    }

    /**
     * The card-testing detector's view of this swipe. {@code suspected} with scope CARD means
     * this card is being tested (decline and freeze it); MERCHANT means this merchant is being
     * used to test many cards (decline small swipes there).
     */
    public record CardTestingVerdict(boolean suspected, Scope scope, String detail) {

        public enum Scope { CARD, MERCHANT }

        public static CardTestingVerdict clear(String detail) {
            return new CardTestingVerdict(false, null, detail);
        }
    }

    /**
     * The inputs that cost something to read. Each is only asked for when a rule needs it.
     *
     * @param cardTesting returns null when the detector doesn't apply (for example, a large amount);
     *                    null itself turns the check off
     * @param agent       the agent-mandate rules, or null for an ordinary card
     */
    public record Lookups(LongSupplier spentThisMonth, LongSupplier availableBalance, VelocityLookup velocity,
                          Supplier<CardTestingVerdict> cardTesting, AgentContext agent) {

        public Lookups {
            velocity = velocity == null ? VelocityLookup.NONE : velocity;
        }
    }

    public record CardState(CardStatus status, CardControls controls) {
    }

    /** One rule that was checked. {@code detail} explains the outcome in plain words. */
    public record RuleCheck(String rule, boolean passed, String detail) {
    }

    public record Decision(boolean approved, DeclineReason declineReason, List<RuleCheck> checks) {

        public Decision {
            checks = List.copyOf(checks);
        }
    }

    public static Decision evaluate(CardState card,
                                    Swipe swipe,
                                    Predicate<String> currencySupported,
                                    LongSupplier spentThisMonth,
                                    LongSupplier availableBalance) {
        return evaluate(card, swipe, currencySupported, spentThisMonth, availableBalance, null);
    }

    /** Same as above, plus the agent-mandate rules when {@code agent} is not null. */
    public static Decision evaluate(CardState card,
                                    Swipe swipe,
                                    Predicate<String> currencySupported,
                                    LongSupplier spentThisMonth,
                                    LongSupplier availableBalance,
                                    AgentContext agent) {
        return evaluate(card, swipe, currencySupported,
                new Lookups(spentThisMonth, availableBalance, VelocityLookup.NONE, null, agent));
    }

    public static Decision evaluate(CardState card, Swipe swipe, Predicate<String> currencySupported,
                                    Lookups lookups) {
        AgentContext agent = lookups.agent();
        List<RuleCheck> checks = new ArrayList<>();
        CardControls controls = card.controls() == null ? CardControls.NONE : card.controls();
        Money amount = Money.of(swipe.amountMinor(), currencyOrUsd(swipe.currency()));

        // 1. Card must be usable
        if (card.status() == CardStatus.FROZEN) {
            return decline(checks, "card_active", DeclineReason.CARD_FROZEN, "Card is frozen");
        }
        if (card.status() == CardStatus.CLOSED) {
            return decline(checks, "card_active", DeclineReason.CARD_CLOSED, "Card is closed");
        }
        checks.add(pass("card_active", "Card is active"));

        // 2. Currency
        if (!currencySupported.test(swipe.currency())) {
            return decline(checks, "currency_supported", DeclineReason.CURRENCY_NOT_SUPPORTED,
                    swipe.currency() + " is not supported");
        }
        checks.add(pass("currency_supported", swipe.currency() + " is supported"));

        // 2a. Card testing: bursts of tiny swipes on this card, or across many cards at this merchant
        if (lookups.cardTesting() != null) {
            CardTestingVerdict testing = lookups.cardTesting().get();
            if (testing != null) {
                if (testing.suspected()) {
                    return decline(checks, "card_testing", DeclineReason.SUSPECTED_CARD_TESTING, testing.detail());
                }
                checks.add(pass("card_testing", testing.detail()));
            }
        }

        // 2b. Agent mandate: expiry, single use, merchant, and the copilot's intent verdict
        if (agent != null) {
            Decision declined = checkMandate(agent, swipe, checks);
            if (declined != null) {
                return declined;
            }
        }

        // 3. Blocked merchant categories
        if (controls.blockedMccs() != null) {
            if (controls.blockedMccs().contains(swipe.mcc())) {
                return decline(checks, "category_not_blocked", DeclineReason.MERCHANT_CATEGORY_BLOCKED,
                        "Merchant category " + swipe.mcc() + " is blocked on this card");
            }
            checks.add(pass("category_not_blocked", "Merchant category " + swipe.mcc() + " is not blocked"));
        }

        // 4. Allowed merchant categories
        if (controls.allowedMccs() != null) {
            if (!controls.allowedMccs().contains(swipe.mcc())) {
                return decline(checks, "category_allowed", DeclineReason.MERCHANT_CATEGORY_BLOCKED,
                        "Merchant category " + swipe.mcc() + " is not in this card's allowed list");
            }
            checks.add(pass("category_allowed", "Merchant category " + swipe.mcc() + " is allowed"));
        }

        // 5. Per-purchase limit
        if (controls.perTxnLimitMinor() != null) {
            Money limit = Money.of(controls.perTxnLimitMinor(), amount.currency().getCurrencyCode());
            if (amount.isGreaterThan(limit)) {
                return decline(checks, "per_purchase_limit", DeclineReason.OVER_TRANSACTION_LIMIT,
                        amount + " is over the " + limit + " per-purchase limit");
            }
            checks.add(pass("per_purchase_limit", amount + " is within the " + limit + " per-purchase limit"));
        }

        // 6. Monthly limit (only now do we query this month's spend)
        if (controls.monthlyLimitMinor() != null) {
            String currency = amount.currency().getCurrencyCode();
            Money limit = Money.of(controls.monthlyLimitMinor(), currency);
            Money spent = Money.of(lookups.spentThisMonth().getAsLong(), currency);
            Money after = spent.plus(amount);
            if (after.isGreaterThan(limit)) {
                return decline(checks, "monthly_limit", DeclineReason.OVER_MONTHLY_LIMIT,
                        "Spent " + spent + " this month; " + amount + " more would pass the " + limit + " limit");
            }
            checks.add(pass("monthly_limit", "Spent " + after + " of " + limit + " this month after this purchase"));
        }

        // 6a. Velocity: approved swipes in rolling windows (one query per window)
        if (controls.velocity() != null) {
            String currency = amount.currency().getCurrencyCode();
            for (VelocityLimit limit : controls.velocity()) {
                Usage used = lookups.velocity().usage(limit.windowMinutes());
                String window = limit.windowLabel();
                if (limit.maxCount() != null && used.count() + 1 > limit.maxCount()) {
                    return decline(checks, "velocity_limit", DeclineReason.VELOCITY_LIMIT,
                            used.count() + " approved swipes in the last " + window + "; the limit is "
                                    + limit.maxCount());
                }
                if (limit.maxAmountMinor() != null) {
                    Money max = Money.of(limit.maxAmountMinor(), currency);
                    Money after = Money.of(used.amountMinor(), currency).plus(amount);
                    if (after.isGreaterThan(max)) {
                        return decline(checks, "velocity_limit", DeclineReason.VELOCITY_LIMIT,
                                Money.of(used.amountMinor(), currency) + " approved in the last " + window + "; "
                                        + amount + " more would pass the " + max + " limit");
                    }
                }
                checks.add(pass("velocity_limit", describeUsage(limit, used, amount)));
            }
        }

        // 6b. Agent's total budget
        if (agent != null && agent.mandate().budgetMinor() != null) {
            String currency = amount.currency().getCurrencyCode();
            Money budget = Money.of(agent.mandate().budgetMinor(), currency);
            Money spent = Money.of(agent.spentSoFar().getAsLong(), currency);
            Money after = spent.plus(amount);
            if (after.isGreaterThan(budget)) {
                return decline(checks, "agent_budget", DeclineReason.OUTSIDE_AGENT_MANDATE,
                        "Agent has spent " + spent + "; " + amount + " more would pass its " + budget + " budget");
            }
            checks.add(pass("agent_budget", "Agent spent " + after + " of its " + budget + " budget"));
        }

        // 7. Money in the company's account (only now do we lock it)
        Money available = Money.of(lookups.availableBalance().getAsLong(), amount.currency().getCurrencyCode());
        if (amount.isGreaterThan(available)) {
            return decline(checks, "sufficient_funds", DeclineReason.INSUFFICIENT_FUNDS,
                    "Company has " + available + " available, needs " + amount);
        }
        checks.add(pass("sufficient_funds", "Company has " + available + " available"));

        return new Decision(true, null, checks);
    }

    private static Decision checkMandate(AgentContext agent, Swipe swipe, List<RuleCheck> checks) {
        AgentMandate mandate = agent.mandate();
        DeclineReason outside = DeclineReason.OUTSIDE_AGENT_MANDATE;
        if (mandate.expiresAt() != null) {
            if (!agent.now().isBefore(mandate.expiresAt())) {
                return decline(checks, "agent_mandate_active", outside, "Agent mandate expired at " + mandate.expiresAt());
            }
            checks.add(pass("agent_mandate_active", "Agent mandate is valid until " + mandate.expiresAt()));
        }
        if (mandate.singleUse()) {
            if (agent.approvedSoFar().getAsLong() > 0) {
                return decline(checks, "agent_single_use", outside, "Single-use agent card was already used");
            }
            checks.add(pass("agent_single_use", "First purchase on this single-use agent card"));
        }
        if (mandate.allowedMerchants() != null) {
            String name = swipe.merchantName() == null ? "" : normalize(swipe.merchantName());
            boolean allowed = mandate.allowedMerchants().stream().anyMatch(m -> normalize(m).equals(name));
            if (!allowed) {
                return decline(checks, "agent_merchant_allowed", outside,
                        swipe.merchantName() + " is not one of the agent's allowed merchants");
            }
            checks.add(pass("agent_merchant_allowed", swipe.merchantName() + " is an allowed merchant"));
        }
        if (mandate.requireIntent()) {
            AgentIntent intent = agent.intent();
            if (intent == null) {
                return decline(checks, "agent_intent", outside,
                        "No verified purchase intent: agent cards pay through the agent purchase API");
            }
            String reason = intent.reason() == null || intent.reason().isBlank() ? "" : ": " + intent.reason();
            if (!intent.consistent()) {
                return decline(checks, "agent_intent", outside, "Copilot judged the purchase " + intent.verdict() + reason);
            }
            checks.add(pass("agent_intent", "Copilot judged the purchase consistent with the mandate" + reason));
        }
        if (mandate.approvalAboveMinor() != null) {
            String currency = currencyOrUsd(swipe.currency());
            Money threshold = Money.of(mandate.approvalAboveMinor(), currency);
            Money amount = Money.of(swipe.amountMinor(), currency);
            if (mandate.needsApproval(swipe.amountMinor())) {
                if (agent.approvedBy() == null) {
                    return decline(checks, "agent_human_approval", outside,
                            amount + " is over the " + threshold + " a person must approve, and nobody has");
                }
                checks.add(pass("agent_human_approval", "Approved by " + agent.approvedBy()
                        + " (over the " + threshold + " approval threshold)"));
            } else {
                checks.add(pass("agent_human_approval", amount + " is within the " + threshold
                        + " the agent may spend without asking"));
            }
        }
        return null;
    }

    private static String describeUsage(VelocityLimit limit, Usage used, Money amount) {
        String currency = amount.currency().getCurrencyCode();
        List<String> parts = new ArrayList<>();
        if (limit.maxCount() != null) {
            parts.add((used.count() + 1) + " of " + limit.maxCount() + " swipes");
        }
        if (limit.maxAmountMinor() != null) {
            parts.add(Money.of(used.amountMinor(), currency).plus(amount) + " of "
                    + Money.of(limit.maxAmountMinor(), currency));
        }
        return String.join(", ", parts) + " in the last " + limit.windowLabel() + " after this purchase";
    }

    private static String normalize(String merchant) {
        return merchant.strip().toLowerCase(Locale.ROOT);
    }

    private static RuleCheck pass(String rule, String detail) {
        return new RuleCheck(rule, true, detail);
    }

    private static Decision decline(List<RuleCheck> checks, String rule, DeclineReason reason, String detail) {
        checks.add(new RuleCheck(rule, false, detail));
        return new Decision(false, reason, checks);
    }

    /** Lets an unknown currency still produce a readable decline instead of a crash. */
    private static String currencyOrUsd(String currency) {
        try {
            java.util.Currency.getInstance(currency);
            return currency;
        } catch (IllegalArgumentException | NullPointerException e) {
            return "USD";
        }
    }
}
