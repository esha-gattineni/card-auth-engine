package com.cardauth.engine.risk;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.http.MediaType.APPLICATION_JSON;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.cardauth.engine.authorization.AuthorizationResponse;
import com.cardauth.engine.authorization.AuthorizationService;
import com.cardauth.engine.authorization.DeclineReason;
import com.cardauth.engine.card.Card;
import com.cardauth.engine.card.CardControls;
import com.cardauth.engine.card.CardStatus;
import com.cardauth.engine.card.VelocityLimit;
import com.cardauth.engine.support.PostgresTestBase;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.web.servlet.MockMvc;

class RiskApiTest extends PostgresTestBase {

    @Autowired
    AuthorizationService authorizations;

    @Autowired
    MockMvc mvc;

    @Autowired
    JdbcClient jdbc;

    static String uniqueMerchant(String name) {
        return name + " " + UUID.randomUUID().toString().substring(0, 6);
    }

    @Test
    void velocityLimitDeclinesTheThirdSwipeInAnHour() {
        Card card = newCard(newCompany(100_000),
                CardControls.NONE.withVelocity(List.of(new VelocityLimit(60, 2, null))));

        assertThat(authorizations.authorize(swipe(card.id(), 5_000, "5812")).approved()).isTrue();
        assertThat(authorizations.authorize(swipe(card.id(), 5_000, "5812")).approved()).isTrue();
        AuthorizationResponse third = authorizations.authorize(swipe(card.id(), 5_000, "5812"));

        assertThat(third.declineReason()).isEqualTo(DeclineReason.VELOCITY_LIMIT);
    }

    @Test
    void declinedSwipesDontCountTowardsVelocity() {
        Card card = newCard(newCompany(100_000),
                new CardControls(10_000L, null, null, null, List.of(new VelocityLimit(60, 1, null))));

        assertThat(authorizations.authorize(swipe(card.id(), 50_000, "5812")).declineReason())
                .isEqualTo(DeclineReason.OVER_TRANSACTION_LIMIT);
        assertThat(authorizations.authorize(swipe(card.id(), 5_000, "5812")).approved()).isTrue();
    }

    @Test
    void velocityLimitsAreSavedThroughTheApiAndValidated() throws Exception {
        Card card = newCard(newCompany(100_000), null);

        mvc.perform(put("/cards/{id}/controls", card.id()).contentType(APPLICATION_JSON).content("""
                        {"velocity": [{"window_minutes": 10, "max_count": 3},
                                      {"window_minutes": 1440, "max_amount_minor": 100000}]}
                        """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.controls.velocity[0].window_minutes").value(10))
                .andExpect(jsonPath("$.controls.velocity[1].max_amount_minor").value(100000));

        mvc.perform(put("/cards/{id}/controls", card.id()).contentType(APPLICATION_JSON).content("""
                        {"velocity": [{"window_minutes": 10}]}
                        """))
                .andExpect(status().isBadRequest());
    }

    @Test
    void aCardHitWithTinySwipesIsDeclinedFrozenAndAlerted() {
        UUID company = newCompany(100_000);
        Card card = newCard(company, null);
        String shop = uniqueMerchant("Tiny Shop");

        List<AuthorizationResponse> responses = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            responses.add(authorizations.authorize(swipeAt(card.id(), 75, "5999", shop)));
        }

        assertThat(responses.subList(0, 4)).allSatisfy(r -> assertThat(r.approved()).isTrue());
        assertThat(responses.get(4).declineReason()).isEqualTo(DeclineReason.SUSPECTED_CARD_TESTING);
        assertThat(cardService.get(card.id()).status()).isEqualTo(CardStatus.FROZEN);
        assertThat(jdbc.sql("SELECT action FROM risk_alerts WHERE card_id = :id AND kind = 'card_testing_card'")
                .param("id", card.id()).query(String.class).single()).isEqualTo("card_frozen");
        // The next swipe, even a big one, hits the frozen card
        assertThat(authorizations.authorize(swipe(card.id(), 50_000, "5812")).declineReason())
                .isEqualTo(DeclineReason.CARD_FROZEN);
    }

    @Test
    void tinySwipesAtThreeMerchantsAlsoLookLikeTesting() {
        Card card = newCard(newCompany(100_000), null);

        authorizations.authorize(swipeAt(card.id(), 50, "5999", uniqueMerchant("A")));
        authorizations.authorize(swipeAt(card.id(), 50, "5999", uniqueMerchant("B")));
        AuthorizationResponse third = authorizations.authorize(swipeAt(card.id(), 50, "5999", uniqueMerchant("C")));

        assertThat(third.declineReason()).isEqualTo(DeclineReason.SUSPECTED_CARD_TESTING);
    }

    @Test
    void normalSizedSwipesNeverTriggerTheDetector() {
        Card card = newCard(newCompany(1_000_000), null);
        String shop = uniqueMerchant("Coffee");

        for (int i = 0; i < 8; i++) {
            assertThat(authorizations.authorize(swipeAt(card.id(), 450, "5814", shop)).approved()).isTrue();
        }
        assertThat(cardService.get(card.id()).status()).isEqualTo(CardStatus.ACTIVE);
    }

    @Test
    void aMerchantTestingManyCardsIsBlockedForTinySwipesOnly() throws Exception {
        UUID company = newCompany(100_000);
        String merchant = uniqueMerchant("QuickDonate");
        List<DeclineReason> reasons = new ArrayList<>();
        for (int i = 0; i < 6; i++) {
            Card card = newCard(company, null);
            reasons.add(authorizations.authorize(swipeAt(card.id(), 60, "8398", merchant)).declineReason());
        }

        assertThat(reasons.subList(0, 4)).containsOnlyNulls();
        assertThat(reasons.subList(4, 6)).containsOnly(DeclineReason.SUSPECTED_CARD_TESTING);
        assertThat(jdbc.sql("SELECT count(*) FROM risk_alerts WHERE merchant_name = :m AND kind = 'card_testing_merchant'")
                .param("m", merchant).query(Long.class).single()).isEqualTo(1);
        // Victim cards aren't frozen, and a real purchase at the merchant still works
        Card honest = newCard(company, null);
        assertThat(authorizations.authorize(swipeAt(honest.id(), 2_500, "8398", merchant)).approved()).isTrue();

        mvc.perform(get("/risk/alerts").param("company_id", company.toString()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[?(@.merchant_name == '" + merchant + "')].action").value("merchant_blocked"));
    }

    @Test
    void theAttackSimulatorTripsTheDetector() throws Exception {
        mvc.perform(post("/simulator/card-testing-attack"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.attempts").value(13))
                .andExpect(jsonPath("$.declined_for_card_testing").value(org.hamcrest.Matchers.greaterThanOrEqualTo(3)))
                .andExpect(jsonPath("$.cards_frozen").value(1));
    }
}
