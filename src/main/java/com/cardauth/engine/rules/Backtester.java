package com.cardauth.engine.rules;

import com.cardauth.engine.authorization.AuthorizationRules;
import com.cardauth.engine.authorization.AuthorizationRules.CardState;
import com.cardauth.engine.authorization.AuthorizationRules.CardTestingVerdict;
import com.cardauth.engine.authorization.AuthorizationRules.Decision;
import com.cardauth.engine.authorization.AuthorizationRules.Lookups;
import com.cardauth.engine.authorization.AuthorizationRules.RuleCheck;
import com.cardauth.engine.authorization.AuthorizationRules.Swipe;
import com.cardauth.engine.authorization.AuthorizationRules.Usage;
import com.cardauth.engine.authorization.DeclineReason;
import com.cardauth.engine.card.CardControls;
import com.cardauth.engine.card.CardStatus;
import java.time.Duration;
import java.time.Instant;
import java.time.YearMonth;
import java.time.ZoneOffset;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;

/**
 * Replays a card's past swipes against draft rules: "if these rules had been live, which
 * swipes would they have declined, and which would they have let through?"
 *
 * <p>Pure logic, no database. The replay is stateful: a swipe the draft declines doesn't count
 * towards later monthly or velocity totals, and one it approves does, exactly as if the draft
 * had been live. What the draft can't change is kept from history:
 * <ul>
 *   <li>Declines that don't depend on the card's rules (frozen or closed card, unsupported
 *       currency, card testing, an agent's mandate) stay declined.</li>
 *   <li>Money: a swipe that failed for insufficient funds still fails. Every other swipe is
 *       assumed to have had the funds, since the company's balance at the time depended on
 *       swipes at every card, not just this one.</li>
 * </ul>
 */
public final class Backtester {

    /** Declines the card's rules had nothing to do with: the replay keeps them. */
    private static final Set<DeclineReason> KEPT = EnumSet.of(
            DeclineReason.CARD_FROZEN, DeclineReason.CARD_CLOSED, DeclineReason.CURRENCY_NOT_SUPPORTED,
            DeclineReason.SUSPECTED_CARD_TESTING, DeclineReason.OUTSIDE_AGENT_MANDATE,
            DeclineReason.STAND_IN_DECLINED);

    /** The most changed swipes listed in a report. Counts and totals always cover everything. */
    public static final int MAX_CHANGES_LISTED = 100;

    private Backtester() {
    }

    /**
     * One past swipe.
     *
     * @param replay false for history before the backtest window: it isn't re-decided, it only
     *               fills the monthly and velocity totals the first replayed swipes see
     */
    public record PastSwipe(UUID authorizationId, Instant at, long amountMinor, String currency, String mcc,
                            String merchantName, boolean approved, DeclineReason declineReason, boolean replay) {
    }

    public record Totals(int approved, long approvedMinor, int declined) {
    }

    /** A swipe the draft would have decided differently. */
    public record Change(UUID authorizationId, Instant at, String merchantName, String mcc, long amountMinor,
                         boolean wasApproved, DeclineReason wasDeclineReason,
                         boolean nowApproved, DeclineReason nowDeclineReason, String detail) {
    }

    public record Report(Instant from, Instant to, int swipes, Totals current, Totals draft,
                         int newlyDeclined, long newlyDeclinedMinor, int newlyApproved, long newlyApprovedMinor,
                         Map<DeclineReason, Integer> draftDeclinesByReason, List<Change> changes,
                         boolean changesTruncated, List<String> assumptions) {
    }

    /** {@code history} must be oldest first. */
    public static Report run(CardControls draft, List<PastSwipe> history, Instant from, Instant to) {
        CardControls controls = draft == null ? CardControls.NONE : draft;
        Duration longest = Duration.ofMinutes(Math.max(1, controls.longestVelocityWindowMinutes()));
        Deque<PastSwipe> recent = new ArrayDeque<>(); // approved swipes inside the longest velocity window
        Map<YearMonth, Long> monthly = new HashMap<>();

        int swipes = 0;
        int curApproved = 0;
        long curApprovedMinor = 0;
        int newApproved = 0;
        long newApprovedMinor = 0;
        int newlyDeclined = 0;
        long newlyDeclinedMinor = 0;
        int newlyApproved = 0;
        long newlyApprovedMinor = 0;
        Map<DeclineReason, Integer> byReason = new TreeMap<>();
        List<Change> changes = new ArrayList<>();
        boolean truncated = false;

        for (PastSwipe past : history) {
            while (!recent.isEmpty() && !recent.peekFirst().at().isAfter(past.at().minus(longest))) {
                recent.removeFirst();
            }
            YearMonth month = YearMonth.from(past.at().atZone(ZoneOffset.UTC));

            if (!past.replay()) {
                if (past.approved()) {
                    recent.addLast(past);
                    monthly.merge(month, past.amountMinor(), Long::sum);
                }
                continue;
            }

            Decision decision = decide(controls, past, recent, monthly.getOrDefault(month, 0L));
            swipes++;
            if (past.approved()) {
                curApproved++;
                curApprovedMinor += past.amountMinor();
            }
            if (decision.approved()) {
                newApproved++;
                newApprovedMinor += past.amountMinor();
                recent.addLast(past);
                monthly.merge(month, past.amountMinor(), Long::sum);
            } else {
                byReason.merge(decision.declineReason(), 1, Integer::sum);
            }

            boolean changed = decision.approved() != past.approved();
            if (changed) {
                if (past.approved()) {
                    newlyDeclined++;
                    newlyDeclinedMinor += past.amountMinor();
                } else {
                    newlyApproved++;
                    newlyApprovedMinor += past.amountMinor();
                }
                if (changes.size() < MAX_CHANGES_LISTED) {
                    changes.add(new Change(past.authorizationId(), past.at(), past.merchantName(), past.mcc(),
                            past.amountMinor(), past.approved(), past.declineReason(), decision.approved(),
                            decision.declineReason(), lastDetail(decision)));
                } else {
                    truncated = true;
                }
            }
        }

        return new Report(from, to, swipes,
                new Totals(curApproved, curApprovedMinor, swipes - curApproved),
                new Totals(newApproved, newApprovedMinor, swipes - newApproved),
                newlyDeclined, newlyDeclinedMinor, newlyApproved, newlyApprovedMinor,
                byReason, changes, truncated, List.of(
                        "Declines unrelated to the card's rules (frozen card, card testing, agent mandate, "
                                + "unsupported currency) are kept as they were.",
                        "Swipes declined for insufficient funds stay declined; every other swipe is assumed "
                                + "to have had the funds.",
                        "Monthly and velocity totals are rebuilt from the swipes the draft would have approved."));
    }

    private static Decision decide(CardControls controls, PastSwipe past, Deque<PastSwipe> recent, long spentThisMonth) {
        DeclineReason was = past.declineReason();
        if (!past.approved() && was != null && KEPT.contains(was)) {
            return new Decision(false, was, List.of(new RuleCheck("kept_from_history", false,
                    "Declined for a reason the card's rules don't control (" + was.dbValue() + ")")));
        }
        boolean hadFunds = was != DeclineReason.INSUFFICIENT_FUNDS;
        return AuthorizationRules.evaluate(
                new CardState(CardStatus.ACTIVE, controls),
                new Swipe(past.amountMinor(), past.currency(), past.mcc(), past.merchantName()),
                currency -> true,
                new Lookups(
                        () -> spentThisMonth,
                        () -> hadFunds ? Long.MAX_VALUE / 4 : past.amountMinor() - 1,
                        window -> usage(recent, past.at().minus(Duration.ofMinutes(window))),
                        () -> (CardTestingVerdict) null,
                        null));
    }

    private static Usage usage(Deque<PastSwipe> recent, Instant since) {
        long count = 0;
        long total = 0;
        for (PastSwipe s : recent) {
            if (s.at().isAfter(since)) {
                count++;
                total += s.amountMinor();
            }
        }
        return new Usage(count, total);
    }

    private static String lastDetail(Decision decision) {
        List<RuleCheck> checks = decision.checks();
        return checks.isEmpty() ? null : checks.get(checks.size() - 1).detail();
    }
}
