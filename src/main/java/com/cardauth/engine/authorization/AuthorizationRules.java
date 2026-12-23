package com.cardauth.engine.authorization;

import com.cardauth.engine.card.CardControls;
import com.cardauth.engine.card.CardStatus;
import com.cardauth.engine.card.VelocityLimit;
import com.cardauth.engine.money.Money;
import java.util.ArrayList;
import java.util.List;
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
     */
    public record Lookups(LongSupplier spentThisMonth, LongSupplier availableBalance, VelocityLookup velocity,
                          Supplier<CardTestingVerdict> cardTesting) {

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
        return evaluate(card, swipe, currencySupported,
                new Lookups(spentThisMonth, availableBalance, VelocityLookup.NONE, null));
    }

    public static Decision evaluate(CardState card, Swipe swipe, Predicate<String> currencySupported,
                                    Lookups lookups) {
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

        // 7. Money in the company's account (only now do we lock it)
        Money available = Money.of(lookups.availableBalance().getAsLong(), amount.currency().getCurrencyCode());
        if (amount.isGreaterThan(available)) {
            return decline(checks, "sufficient_funds", DeclineReason.INSUFFICIENT_FUNDS,
                    "Company has " + available + " available, needs " + amount);
        }
        checks.add(pass("sufficient_funds", "Company has " + available + " available"));

        return new Decision(true, null, checks);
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
