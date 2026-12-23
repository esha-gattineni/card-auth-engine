package com.cardauth.engine.simulator;

import com.cardauth.engine.authorization.AuthorizationRequest;
import com.cardauth.engine.authorization.AuthorizationResponse;
import com.cardauth.engine.authorization.AuthorizationService;
import com.cardauth.engine.authorization.DeclineReason;
import com.cardauth.engine.card.Card;
import com.cardauth.engine.card.CardService;
import com.cardauth.engine.card.CardStatus;
import com.cardauth.engine.company.CompanyService;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/**
 * Plays a card-testing attack against the engine, for the dashboard's "Attack" button.
 *
 * <p>The story: a batch of a company's card numbers leaked. A fraudster checks which ones work
 * with tiny purchases at a small online merchant, then hammers one good card at several shops.
 * The engine should flag the merchant, freeze the tested card and raise alerts, while the
 * company's real cards keep working.
 */
@Component
public class CardTestingAttack {

    static final String COMPANY_NAME = "Northwind Labs (leaked cards)";
    private static final int BATCH = 7;
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final List<String> SHOPS = List.of("PixelPrint Shop", "eGift Hub", "StreamBox Trial",
            "Parking Meter 42", "Charity Run Pledge", "App Store Mini");

    private final AuthorizationService authorizations;
    private final CompanyService companies;
    private final CardService cards;
    private final JdbcClient jdbc;

    public CardTestingAttack(AuthorizationService authorizations, CompanyService companies, CardService cards,
                             JdbcClient jdbc) {
        this.authorizations = authorizations;
        this.companies = companies;
        this.cards = cards;
        this.jdbc = jdbc;
    }

    public record Attempt(String phase, String cardLast4, String merchantName, long amountMinor, boolean approved,
                          String declineReason) {
    }

    public record AttackResult(String merchantName, int attempts, int approved, int declinedForCardTesting,
                               int cardsFrozen, List<Attempt> log) {
    }

    public AttackResult run() {
        UUID companyId = victimCompany();
        List<Card> batch = new ArrayList<>();
        for (int i = 0; i < BATCH; i++) {
            batch.add(cards.create(companyId, "Leaked card " + (i + 1), null));
        }
        String merchant = "QuickDonate #" + (1000 + RANDOM.nextInt(9000));
        List<Attempt> log = new ArrayList<>();

        // Phase 1: one tiny swipe per leaked card at the same small merchant
        for (Card card : batch) {
            log.add(attempt("merchant_sweep", card, merchant, "8398", 50 + RANDOM.nextInt(50)));
        }
        // Phase 2: the fraudster picks one card and tries it at several shops
        Card target = batch.get(0);
        for (String shop : SHOPS) {
            log.add(attempt("card_hammering", target, shop, "5999", 25 + RANDOM.nextInt(150)));
        }

        int approved = (int) log.stream().filter(Attempt::approved).count();
        int flagged = (int) log.stream()
                .filter(a -> DeclineReason.SUSPECTED_CARD_TESTING.dbValue().equals(a.declineReason())).count();
        int frozen = (int) batch.stream().filter(c -> cards.get(c.id()).status() == CardStatus.FROZEN).count();
        return new AttackResult(merchant, log.size(), approved, flagged, frozen, log);
    }

    private Attempt attempt(String phase, Card card, String merchant, String mcc, long amountMinor) {
        AuthorizationRequest request = new AuthorizationRequest("attack_" + UUID.randomUUID(), card.id(), amountMinor,
                "USD", new AuthorizationRequest.Merchant(merchant, mcc, "US"));
        AuthorizationResponse response = authorizations.authorize(request);
        return new Attempt(phase, card.last4(), merchant, amountMinor, response.approved(),
                response.declineReason() == null ? null : response.declineReason().dbValue());
    }

    private UUID victimCompany() {
        return jdbc.sql("SELECT id FROM companies WHERE name = :name")
                .param("name", COMPANY_NAME)
                .query(UUID.class)
                .optional()
                .orElseGet(() -> {
                    UUID id = companies.create(COMPANY_NAME).id();
                    companies.fund(id, 500_000);
                    return id;
                });
    }
}
