package com.cardauth.engine.authorization;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.http.MediaType.APPLICATION_JSON;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.cardauth.engine.authorization.AuthorizationRequest.Merchant;
import com.cardauth.engine.error.ApiException;
import com.cardauth.engine.ledger.Balances;
import com.cardauth.engine.network.CardNetworkGateway;
import com.cardauth.engine.network.Reconciliation;
import com.cardauth.engine.support.PostgresTestBase;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;

/**
 * A payment id belongs to one payment. A true retry gets the original answer; the same id
 * with a different payment is refused and an operator is told.
 */
class ReusedPaymentIdTest extends PostgresTestBase {

    @Autowired
    AuthorizationService engine;

    @Autowired
    CardNetworkGateway network;

    @Autowired
    EngineAvailability availability;

    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    MockMvc mvc;

    @AfterEach
    void engineBackOnline() {
        if (!availability.isOnline() || network.queueSize() > 0) {
            network.bringEngineBack();
        }
    }

    @Test
    void anApprovalIsNotReplayedForAnotherCardAndAmount() throws Exception {
        UUID companyA = newCompany(100_000);
        UUID companyB = newCompany(100_000);
        AuthorizationRequest original = payment(newCard(companyA, null).id(), 5_000);
        assertThat(engine.authorize(original).approved()).isTrue();

        mvc.perform(post("/network/authorizations").contentType(APPLICATION_JSON).content("""
                        {"network_auth_id": "%s", "card_id": "%s", "amount_minor": 90000, "currency": "USD",
                         "merchant": {"name": "Electronics", "mcc": "5732", "country": "US"}}
                        """.formatted(original.networkAuthId(), newCard(companyB, null).id())))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error.code").value("network_id_reused"))
                .andExpect(jsonPath("$.approved").doesNotExist());

        assertThat(companyService.balance(companyA)).isEqualTo(new Balances(95_000, 5_000, "USD"));
        assertThat(companyService.balance(companyB)).isEqualTo(new Balances(100_000, 0, "USD"));
        // The operator sees it, under the company whose payment the id belongs to
        String alert = "$[?(@.network_auth_id == '" + original.networkAuthId() + "')]";
        mvc.perform(get("/risk/alerts").param("company_id", companyA.toString()))
                .andExpect(jsonPath(alert + ".kind").value("payment_id_reused"))
                .andExpect(jsonPath(alert + ".action").value("payment_refused"))
                .andExpect(jsonPath(alert + ".detail").value("First used for USD 50.00 at Cafe; "
                        + "sent again for USD 900.00 at Electronics. Different: card, amount, merchant."));
        mvc.perform(get("/risk/alerts").param("company_id", companyB.toString()))
                .andExpect(jsonPath(alert).isEmpty());
    }

    static Stream<AuthorizationRequest> oneFieldChanged() {
        UUID card = UUID.randomUUID(); // replaced with the real card in the test, except for the first
        Merchant cafe = new Merchant("Cafe", "5812", "US");
        return Stream.of(
                new AuthorizationRequest("another card", UUID.randomUUID(), 5_000, "USD", cafe),
                new AuthorizationRequest("amount", card, 5_001, "USD", cafe),
                new AuthorizationRequest("currency", card, 5_000, "ZZZ", cafe),
                new AuthorizationRequest("merchant name", card, 5_000, "USD", new Merchant("Bar", "5812", "US")),
                new AuthorizationRequest("mcc", card, 5_000, "USD", new Merchant("Cafe", "7995", "US")),
                new AuthorizationRequest("country", card, 5_000, "USD", new Merchant("Cafe", "5812", null)));
    }

    @ParameterizedTest
    @MethodSource("oneFieldChanged")
    void changingAnyOneFieldIsRefused(AuthorizationRequest changed) {
        AuthorizationRequest original = payment(newCard(newCompany(100_000), null).id(), 5_000);
        engine.authorize(original);
        UUID card = changed.networkAuthId().equals("another card") ? changed.cardId() : original.cardId();

        assertRefused(() -> engine.authorize(new AuthorizationRequest(original.networkAuthId(), card,
                changed.amountMinor(), changed.currency(), changed.merchant())));
    }

    @Test
    void aTrueRetryStillGetsTheOriginalAnswerAndNoAlert() {
        UUID card = newCard(newCompany(100_000), null).id();
        AuthorizationRequest approved = payment(card, 5_000);
        AuthorizationRequest declined = payment(card, 500_000);
        AuthorizationRequest noCountry = new AuthorizationRequest("net_" + UUID.randomUUID(), card, 1_000, "USD",
                new Merchant("Cafe", "5812", null));

        for (AuthorizationRequest request : List.of(approved, declined, noCountry)) {
            AuthorizationResponse first = engine.authorize(request);
            assertThat(engine.authorize(request)).isEqualTo(first);
            assertThat(alerts(request)).isEmpty();
        }
    }

    @Test
    void aReusedIdStaysRefusedAfterADecline() {
        UUID company = newCompany(10_000);
        AuthorizationRequest declined = payment(newCard(company, null).id(), 50_000);
        assertThat(engine.authorize(declined).approved()).isFalse();

        assertRefused(() -> engine.authorize(changeAmount(declined, 1_000)));
        assertThat(companyService.balance(company)).isEqualTo(new Balances(10_000, 0, "USD"));
    }

    @Test
    void repeatingTheSameBadRequestRaisesOneAlert() {
        AuthorizationRequest original = payment(newCard(newCompany(100_000), null).id(), 5_000);
        engine.authorize(original);

        for (int i = 0; i < 3; i++) {
            assertRefused(() -> engine.authorize(changeAmount(original, 90_000)));
        }
        assertThat(alerts(original)).hasSize(1);
        assertRefused(() -> engine.authorize(changeAmount(original, 70_000))); // a different problem
        assertThat(alerts(original)).hasSize(2);
    }

    /** Both arrive before either is stored: one wins, the other must not inherit its answer. */
    @Test
    void differentPaymentsRacingWithOneIdGiveOneAnswerAndOneRefusal() throws Exception {
        for (int round = 0; round < 10; round++) {
            UUID company = newCompany(1_000_000);
            List<AuthorizationRequest> requests = new ArrayList<>();
            AuthorizationRequest base = payment(newCard(company, null).id(), 1_000);
            requests.add(base);
            requests.add(changeAmount(base, 2_000));                    // same card: meets the re-check under the lock
            requests.add(new AuthorizationRequest(base.networkAuthId(), // other card: meets the UNIQUE constraint
                    newCard(company, null).id(), 3_000, "USD", base.merchant()));

            List<Object> results = runTogether(requests);

            assertThat(results).filteredOn(AuthorizationResponse.class::isInstance).hasSize(1);
            assertThat(results).filteredOn(ApiException.class::isInstance).hasSize(2)
                    .allSatisfy(e -> assertThat(((ApiException) e).code()).isEqualTo("network_id_reused"));
            long stored = jdbc.queryForObject("SELECT amount_minor FROM authorizations WHERE network_auth_id = ?",
                    Long.class, base.networkAuthId());
            assertThat(companyService.balance(company)).isEqualTo(new Balances(1_000_000 - stored, stored, "USD"));
        }
    }

    // ---- stand-in ----------------------------------------------------------

    @Test
    void anAdviceForADifferentPaymentIsRefusedAndFlaggedForReview() {
        UUID company = newCompany(100_000);
        AuthorizationRequest original = payment(newCard(company, null).id(), 5_000);
        engine.recordAdvice(new StandInAdvice(original, true, null));

        assertRefused(() -> engine.recordAdvice(new StandInAdvice(changeAmount(original, 9_000), true, null)));

        assertThat(companyService.balance(company)).isEqualTo(new Balances(95_000, 5_000, "USD"));
        assertThat(alerts(original)).containsExactly("advice_not_recorded");
    }

    @Test
    void anIdFromBeforeTheOutageReusedDuringItShowsUpAsFailedInTheReport() {
        AuthorizationRequest original = payment(newCard(newCompany(100_000), null).id(), 5_000);
        engine.authorize(original);
        network.takeEngineDown();
        network.send(changeAmount(original, 9_000)); // the network can't know the id was used

        Reconciliation report = network.bringEngineBack().report();

        assertThat(report.failed()).isEqualTo(1);
        assertThat(report.synced()).isZero();
        assertThat(alerts(original)).containsExactly("advice_not_recorded");
    }

    @Test
    void theNetworkQueueAlsoRefusesAReusedId() {
        AuthorizationRequest original = payment(newCard(newCompany(100_000), null).id(), 5_000);
        network.takeEngineDown();
        assertThat(network.send(original).approved()).isTrue();

        assertRefused(() -> network.send(changeAmount(original, 14_000)));

        assertThat(network.send(original).approved()).isTrue(); // a true retry is still fine
        assertThat(network.queueSize()).isEqualTo(1);
        assertThat(alerts(original)).containsExactly("payment_refused");
    }

    // ---- helpers -----------------------------------------------------------

    private static AuthorizationRequest payment(UUID cardId, long cents) {
        return new AuthorizationRequest("net_" + UUID.randomUUID(), cardId, cents, "USD",
                new Merchant("Cafe", "5812", "US"));
    }

    private static AuthorizationRequest changeAmount(AuthorizationRequest r, long cents) {
        return new AuthorizationRequest(r.networkAuthId(), r.cardId(), cents, r.currency(), r.merchant());
    }

    private static void assertRefused(org.assertj.core.api.ThrowableAssert.ThrowingCallable call) {
        assertThatThrownBy(call).isInstanceOfSatisfying(ApiException.class,
                e -> assertThat(e.code()).isEqualTo("network_id_reused"));
    }

    private List<String> alerts(AuthorizationRequest request) {
        return jdbc.queryForList("SELECT action FROM risk_alerts WHERE network_auth_id = ? ORDER BY created_at",
                String.class, request.networkAuthId());
    }

    /** Sends all requests at the same instant; each result is a response or the exception thrown. */
    private List<Object> runTogether(List<AuthorizationRequest> requests) throws Exception {
        CountDownLatch go = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(requests.size());
        try {
            List<Future<Object>> futures = new ArrayList<>();
            for (AuthorizationRequest request : requests) {
                futures.add(pool.submit(() -> {
                    go.await();
                    try {
                        return engine.authorize(request);
                    } catch (ApiException e) {
                        return e;
                    }
                }));
            }
            go.countDown();
            List<Object> results = new ArrayList<>();
            for (Future<Object> f : futures) {
                results.add(f.get());
            }
            return results;
        } finally {
            pool.shutdownNow();
        }
    }
}
