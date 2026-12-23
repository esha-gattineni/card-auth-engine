package com.cardauth.engine.authorization;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.http.MediaType.APPLICATION_JSON;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.cardauth.engine.card.Card;
import com.cardauth.engine.card.CardControls;
import com.cardauth.engine.card.CardStatus;
import com.cardauth.engine.ledger.Balances;
import com.cardauth.engine.support.PostgresTestBase;
import com.jayway.jsonpath.JsonPath;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

/** POST /network/authorizations, the hot path, end to end. */
class AuthorizationApiTest extends PostgresTestBase {

    @Autowired
    MockMvc mvc;

    @Autowired
    AuthorizationService authorizations;

    @Autowired
    JdbcTemplate jdbc;

    @Test
    void approvedSwipePlacesAHold() throws Exception {
        UUID company = newCompany(10_000);
        Card card = newCard(company, null);

        authorize(body("net_" + UUID.randomUUID(), card.id(), 4_900, "5817"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.approved").value(true))
                .andExpect(jsonPath("$.authorization_id").isNotEmpty())
                .andExpect(jsonPath("$.available_after_minor").value(5_100))
                .andExpect(jsonPath("$.decision_ms").isNumber())
                .andExpect(jsonPath("$.decline_reason").doesNotExist());

        assertThat(companyService.balance(company)).isEqualTo(new Balances(5_100, 4_900, "USD"));
    }

    @Test
    void declineIsA200WithAReason() throws Exception {
        UUID company = newCompany(1_000);
        Card card = newCard(company, null);

        authorize(body("net_" + UUID.randomUUID(), card.id(), 5_000, "5812"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.approved").value(false))
                .andExpect(jsonPath("$.decline_reason").value("insufficient_funds"));

        assertThat(companyService.balance(company)).isEqualTo(new Balances(1_000, 0, "USD")); // nothing held
    }

    @Test
    void everyDeclineReason() {
        UUID company = newCompany(100_000);
        Card plain = newCard(company, null);
        Card strict = newCard(company, new CardControls(2_000L, 3_000L, List.of("5734", "5817"), List.of("7995")));
        Card frozen = newCard(company, null);
        cardService.changeStatus(frozen.id(), CardStatus.FROZEN);
        Card closed = newCard(company, null);
        cardService.changeStatus(closed.id(), CardStatus.CLOSED);

        assertThat(reason(swipe(frozen.id(), 100, "5817"))).isEqualTo(DeclineReason.CARD_FROZEN);
        assertThat(reason(swipe(closed.id(), 100, "5817"))).isEqualTo(DeclineReason.CARD_CLOSED);
        assertThat(reason(new AuthorizationRequest("net_" + UUID.randomUUID(), plain.id(), 100, "EUR",
                new AuthorizationRequest.Merchant("Paris Cafe", "5812", "FR"))))
                .isEqualTo(DeclineReason.CURRENCY_NOT_SUPPORTED);
        assertThat(reason(swipe(strict.id(), 100, "7995"))).isEqualTo(DeclineReason.MERCHANT_CATEGORY_BLOCKED);
        assertThat(reason(swipe(strict.id(), 100, "5812"))).isEqualTo(DeclineReason.MERCHANT_CATEGORY_BLOCKED);
        assertThat(reason(swipe(strict.id(), 2_001, "5817"))).isEqualTo(DeclineReason.OVER_TRANSACTION_LIMIT);
        assertThat(reason(swipe(strict.id(), 2_000, "5817"))).isNull(); // approved, $20 of $30 used
        assertThat(reason(swipe(strict.id(), 1_001, "5817"))).isEqualTo(DeclineReason.OVER_MONTHLY_LIMIT);
        assertThat(reason(swipe(plain.id(), 1_000_000, "5817"))).isEqualTo(DeclineReason.INSUFFICIENT_FUNDS);
    }

    @Test
    void duplicateSwipeGetsTheSameAnswerAndNoSecondHold() throws Exception {
        UUID company = newCompany(10_000);
        Card card = newCard(company, null);
        String body = body("net_dup_" + UUID.randomUUID(), card.id(), 3_000, "5817");

        String first = authorize(body).andReturn().getResponse().getContentAsString();
        String second = authorize(body).andReturn().getResponse().getContentAsString();

        assertThat(second).isEqualTo(first);
        assertThat(companyService.balance(company)).isEqualTo(new Balances(7_000, 3_000, "USD"));
    }

    @Test
    void simultaneousSwipesCannotSpendTheSameMoney() throws Exception {
        UUID company = newCompany(4_000); // $40
        List<Card> cards = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            cards.add(newCard(company, null)); // different cards, same company
        }

        // 10 swipes of $30 at the same instant. Only one can fit.
        List<AuthorizationResponse> results = runTogether(10, i -> swipe(cards.get(i % cards.size()).id(), 3_000, "5812"));

        assertThat(results).filteredOn(AuthorizationResponse::approved).hasSize(1);
        assertThat(results).filteredOn(r -> !r.approved())
                .allMatch(r -> r.declineReason() == DeclineReason.INSUFFICIENT_FUNDS);
        assertThat(companyService.balance(company)).isEqualTo(new Balances(1_000, 3_000, "USD"));
    }

    @Test
    void simultaneousSwipesOnOneCardCannotBeatTheMonthlyLimit() throws Exception {
        UUID company = newCompany(1_000_000);
        Card card = newCard(company, new CardControls(null, 5_000L, null, null)); // $50 a month

        List<AuthorizationResponse> results = runTogether(8, i -> swipe(card.id(), 2_000, "5812"));

        assertThat(results).filteredOn(AuthorizationResponse::approved).hasSize(2); // 2 x $20 = $40
        assertThat(cardService.get(card.id()).spentThisMonthMinor()).isEqualTo(4_000);
    }

    @Test
    void sameSwipeSentTwiceAtOnceCreatesOneAuthorization() throws Exception {
        UUID company = newCompany(10_000);
        Card card = newCard(company, null);
        AuthorizationRequest request = swipe(card.id(), 2_500, "5817");

        List<AuthorizationResponse> results = runTogether(6, i -> request);

        assertThat(results).extracting(AuthorizationResponse::authorizationId).containsOnly(results.get(0).authorizationId());
        Integer rows = jdbc.queryForObject("SELECT count(*) FROM authorizations WHERE network_auth_id = ?",
                Integer.class, request.networkAuthId());
        assertThat(rows).isEqualTo(1);
        assertThat(companyService.balance(company)).isEqualTo(new Balances(7_500, 2_500, "USD"));
    }

    @Test
    void unknownCardIs404() throws Exception {
        authorize(body("net_" + UUID.randomUUID(), UUID.randomUUID(), 100, "5817"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.error.code").value("card_not_found"));
    }

    @Test
    void invalidRequestsAre400() throws Exception {
        UUID cardId = newCard(newCompany(0), null).id();
        authorize(body("net_1", cardId, 0, "5817")).andExpect(status().isBadRequest());
        authorize(body("net_1", cardId, 100, "58")).andExpect(status().isBadRequest());
        authorize("{\"card_id\": \"" + cardId + "\"}").andExpect(status().isBadRequest());
    }

    @Test
    void theWhyViewShowsEveryRuleThatRan() throws Exception {
        UUID company = newCompany(100_000);
        Card card = newCard(company, new CardControls(1_000L, null, null, null));
        String json = authorize(body("net_" + UUID.randomUUID(), card.id(), 1_500, "5812"))
                .andReturn().getResponse().getContentAsString();
        String id = JsonPath.read(json, "$.authorization_id");

        mvc.perform(get("/authorizations/{id}", id))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("declined"))
                .andExpect(jsonPath("$.card_last4").value(card.last4()))
                .andExpect(jsonPath("$.rules_evaluated[0].rule").value("card_active"))
                .andExpect(jsonPath("$.rules_evaluated[-1:].rule").value(org.hamcrest.Matchers.contains("per_purchase_limit")))
                .andExpect(jsonPath("$.rules_evaluated[-1:].passed").value(org.hamcrest.Matchers.contains(false)));

        mvc.perform(get("/authorizations").param("card_id", card.id().toString()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].id").value(id));
    }

    // ---- helpers ------------------------------------------------------

    private DeclineReason reason(AuthorizationRequest request) {
        return authorizations.authorize(request).declineReason();
    }

    private ResultActions authorize(String body) throws Exception {
        return mvc.perform(post("/network/authorizations").contentType(APPLICATION_JSON).content(body));
    }

    private static String body(String networkId, UUID cardId, long cents, String mcc) {
        return """
                {"network_auth_id": "%s", "card_id": "%s", "amount_minor": %d, "currency": "USD",
                 "merchant": {"name": "Test Merchant %s", "mcc": "%s", "country": "US"}}
                """.formatted(networkId, cardId, cents, networkId, mcc);
    }

    interface RequestFactory {
        AuthorizationRequest make(int i);
    }

    /** Fires all requests at the same instant from separate threads. */
    private List<AuthorizationResponse> runTogether(int count, RequestFactory factory) throws Exception {
        CountDownLatch go = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(count);
        try {
            List<Future<AuthorizationResponse>> futures = new ArrayList<>();
            for (int i = 0; i < count; i++) {
                AuthorizationRequest request = factory.make(i);
                futures.add(pool.submit(() -> {
                    go.await();
                    return authorizations.authorize(request);
                }));
            }
            go.countDown();
            List<AuthorizationResponse> results = new ArrayList<>();
            for (Future<AuthorizationResponse> f : futures) {
                results.add(f.get());
            }
            return results;
        } finally {
            pool.shutdownNow();
        }
    }
}
