package com.cardauth.engine.rules;

import com.cardauth.engine.authorization.DeclineReason;
import com.cardauth.engine.card.Card;
import com.cardauth.engine.card.CardControls;
import com.cardauth.engine.card.CardService;
import com.cardauth.engine.card.ShadowRules;
import com.cardauth.engine.error.ApiException;
import com.cardauth.engine.rules.Backtester.PastSwipe;
import com.cardauth.engine.rules.Backtester.Report;
import com.cardauth.engine.rules.RuleLabRepository.ShadowRow;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.YearMonth;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Safe rule changes: see what a draft would do before it can decline anyone.
 * Backtest replays history; shadow mode runs the draft on live swipes.
 */
@Service
public class RuleLabService {

    public static final int MAX_BACKTEST_DAYS = 90;
    public static final int MAX_BACKTEST_SWIPES = 20_000;
    private static final int SHADOW_SCAN_LIMIT = 10_000;
    private static final int SHADOW_LISTED = 50;

    private final CardService cards;
    private final RuleLabRepository lab;

    public RuleLabService(CardService cards, RuleLabRepository lab) {
        this.cards = cards;
        this.lab = lab;
    }

    @Transactional(readOnly = true)
    public Report backtest(UUID cardId, CardControls draft, Integer days) {
        int window = days == null ? 30 : days;
        if (window < 1 || window > MAX_BACKTEST_DAYS) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "invalid_backtest_window",
                    "days must be between 1 and " + MAX_BACKTEST_DAYS);
        }
        cards.get(cardId); // 404 if missing
        Instant to = Instant.now();
        Instant from = to.minus(Duration.ofDays(window));
        // Seed totals with what came just before the window: the rest of that month, and the
        // longest velocity window.
        Instant monthStart = YearMonth.from(from.atZone(ZoneOffset.UTC)).atDay(1).atStartOfDay(ZoneOffset.UTC).toInstant();
        Instant velocityStart = from.minus(Duration.ofMinutes(draft == null ? 0 : draft.longestVelocityWindowMinutes()));
        Instant seedFrom = monthStart.isBefore(velocityStart) ? monthStart : velocityStart;
        List<PastSwipe> history = lab.history(cardId, seedFrom, from, MAX_BACKTEST_SWIPES);
        return Backtester.run(draft, history, from, to);
    }

    public record ShadowChange(UUID authorizationId, OffsetDateTime at, String merchantName, String mcc,
                               long amountMinor, boolean liveApproved, DeclineReason liveDeclineReason,
                               boolean shadowApproved, DeclineReason shadowDeclineReason) {
    }

    /**
     * @param wouldDecline     swipes live approved that the draft would have declined (sales lost)
     * @param wouldApprove     swipes live declined that the draft would have approved (risk let in)
     */
    public record ShadowReport(int version, OffsetDateTime startedAt, CardControls live, CardControls draft,
                               int swipes, int agreed, int wouldDecline, long wouldDeclineMinor,
                               int wouldApprove, long wouldApproveMinor,
                               Map<DeclineReason, Integer> draftDeclinesByReason, List<ShadowChange> changes) {
    }

    @Transactional(readOnly = true)
    public ShadowReport shadowReport(UUID cardId) {
        Card card = cards.get(cardId);
        ShadowRules shadow = card.shadow();
        if (shadow == null) {
            throw new ApiException(HttpStatus.NOT_FOUND, "no_shadow_rules", "This card has no rules running in shadow");
        }
        List<ShadowRow> rows = lab.shadowResults(cardId, shadow.version(), SHADOW_SCAN_LIMIT);
        int agreed = 0;
        int wouldDecline = 0;
        long wouldDeclineMinor = 0;
        int wouldApprove = 0;
        long wouldApproveMinor = 0;
        Map<DeclineReason, Integer> byReason = new TreeMap<>();
        List<ShadowChange> changes = new ArrayList<>();
        for (ShadowRow r : rows) {
            if (!r.shadowApproved()) {
                byReason.merge(r.shadowDeclineReason(), 1, Integer::sum);
            }
            if (r.approved() == r.shadowApproved()) {
                agreed++;
                continue;
            }
            if (r.approved()) {
                wouldDecline++;
                wouldDeclineMinor += r.amountMinor();
            } else {
                wouldApprove++;
                wouldApproveMinor += r.amountMinor();
            }
            if (changes.size() < SHADOW_LISTED) {
                changes.add(new ShadowChange(r.authorizationId(), r.at(), r.merchantName(), r.mcc(), r.amountMinor(),
                        r.approved(), r.declineReason(), r.shadowApproved(), r.shadowDeclineReason()));
            }
        }
        return new ShadowReport(shadow.version(), shadow.startedAt(), card.controls(), shadow.controls(),
                rows.size(), agreed, wouldDecline, wouldDeclineMinor, wouldApprove, wouldApproveMinor, byReason, changes);
    }
}
