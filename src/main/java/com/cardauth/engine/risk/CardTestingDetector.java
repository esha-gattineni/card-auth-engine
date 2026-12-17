package com.cardauth.engine.risk;

import com.cardauth.engine.authorization.AuthorizationRules.CardTestingVerdict;
import com.cardauth.engine.authorization.AuthorizationRules.CardTestingVerdict.Scope;
import com.cardauth.engine.config.AppProperties;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/**
 * Spots card testing (also called enumeration): someone with a list of stolen card numbers
 * tries each one with a tiny purchase to see which work, then spends big on the good ones.
 *
 * <p>Two patterns, both over the last few minutes and only for tiny amounts:
 * <ul>
 *   <li><b>One card, many tiny swipes</b> (or tiny swipes at several merchants): this card's number
 *       is being tested. Decline and freeze the card.</li>
 *   <li><b>One merchant, many cards</b>: a merchant (often a small online shop or donation page)
 *       is being used to test many numbers. Decline tiny swipes there for the rest of the window.</li>
 * </ul>
 *
 * <p>Swipes over the small-amount threshold never run these queries, so ordinary traffic pays
 * nothing. Declined attempts count too: testers' attempts often fail.
 */
@Component
public class CardTestingDetector {

    private final JdbcClient jdbc;
    private final AppProperties.Risk config;

    public CardTestingDetector(JdbcClient jdbc, AppProperties properties) {
        this.jdbc = jdbc;
        this.config = properties.risk();
    }

    public boolean applies(long amountMinor) {
        return config.cardTestingEnabled() && amountMinor <= config.smallAmountMinor();
    }

    /** Null when the detector doesn't apply to this swipe. Call under the card's row lock. */
    public CardTestingVerdict check(UUID cardId, String merchantName, long amountMinor) {
        if (!applies(amountMinor)) {
            return null;
        }
        int window = config.windowMinutes();

        CardActivity card = cardActivity(cardId, window);
        long attempts = card.attempts() + 1;
        long merchants = card.merchants().contains(merchantName) ? card.merchants().size() : card.merchants().size() + 1;
        if (attempts >= config.cardAttempts() || merchants >= config.cardMerchants()) {
            return new CardTestingVerdict(true, Scope.CARD,
                    attempts + " tiny swipes at " + merchants + (merchants == 1 ? " merchant" : " merchants")
                            + " in " + window + " minutes looks like someone testing this card number");
        }

        if (merchantFlagged(merchantName, window)) {
            return new CardTestingVerdict(true, Scope.MERCHANT,
                    merchantName + " is flagged for card testing: tiny swipes there are declined for "
                            + window + " minutes");
        }
        long cards = otherCardsAtMerchant(merchantName, cardId, window) + 1;
        if (cards >= config.merchantCards()) {
            return new CardTestingVerdict(true, Scope.MERCHANT,
                    cards + " different cards made tiny swipes at " + merchantName + " in " + window
                            + " minutes, which looks like card testing");
        }
        return CardTestingVerdict.clear(attempts + (attempts == 1 ? " tiny swipe" : " tiny swipes")
                + " on this card and " + cards + (cards == 1 ? " card" : " cards") + " at this merchant in "
                + window + " minutes: no sign of card testing");
    }

    private record CardActivity(long attempts, List<String> merchants) {
    }

    private CardActivity cardActivity(UUID cardId, int window) {
        long attempts = jdbc.sql("""
                        SELECT count(*) FROM authorizations
                         WHERE card_id = :cardId AND amount_minor <= :small
                           AND created_at > now() - make_interval(mins => :window)
                        """)
                .param("cardId", cardId)
                .param("small", config.smallAmountMinor())
                .param("window", window)
                .query(Long.class)
                .single();
        List<String> merchants = attempts == 0 ? List.of() : jdbc.sql("""
                        SELECT DISTINCT merchant_name FROM authorizations
                         WHERE card_id = :cardId AND amount_minor <= :small
                           AND created_at > now() - make_interval(mins => :window)
                        """)
                .param("cardId", cardId)
                .param("small", config.smallAmountMinor())
                .param("window", window)
                .query(String.class)
                .list();
        return new CardActivity(attempts, merchants);
    }

    private long otherCardsAtMerchant(String merchantName, UUID cardId, int window) {
        return jdbc.sql("""
                        SELECT count(DISTINCT card_id) FROM authorizations
                         WHERE merchant_name = :merchant AND amount_minor <= :small AND card_id <> :cardId
                           AND created_at > now() - make_interval(mins => :window)
                        """)
                .param("merchant", merchantName)
                .param("small", config.smallAmountMinor())
                .param("cardId", cardId)
                .param("window", window)
                .query(Long.class)
                .single();
    }

    private boolean merchantFlagged(String merchantName, int window) {
        return jdbc.sql("""
                        SELECT EXISTS (SELECT 1 FROM risk_alerts
                                        WHERE kind = 'card_testing_merchant' AND merchant_name = :merchant
                                          AND created_at > now() - make_interval(mins => :window))
                        """)
                .param("merchant", merchantName)
                .param("window", window)
                .query(Boolean.class)
                .single();
    }

    public int windowMinutes() {
        return config.windowMinutes();
    }
}
