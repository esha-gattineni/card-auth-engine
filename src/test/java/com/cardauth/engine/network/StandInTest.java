package com.cardauth.engine.network;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.http.MediaType.APPLICATION_JSON;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.cardauth.engine.authorization.AdviceResult;
import com.cardauth.engine.authorization.AuthStatus;
import com.cardauth.engine.authorization.AuthorizationRequest;
import com.cardauth.engine.authorization.AuthorizationService;
import com.cardauth.engine.authorization.ClearingService;
import com.cardauth.engine.authorization.DeclineReason;
import com.cardauth.engine.authorization.EngineAvailability;
import com.cardauth.engine.authorization.HoldExpiryJob;
import com.cardauth.engine.authorization.ReusedPaymentIds;
import com.cardauth.engine.authorization.StandInAdvice;
import com.cardauth.engine.card.Card;
import com.cardauth.engine.card.CardStatus;
import com.cardauth.engine.error.ApiException;
import com.cardauth.engine.events.LiveEvents;
import com.cardauth.engine.ledger.Balances;
import com.cardauth.engine.ledger.LedgerService;
import com.cardauth.engine.network.CardNetworkGateway.NetworkResult;
import com.cardauth.engine.simulator.CardNetworkSimulator;
import com.cardauth.engine.support.PostgresTestBase;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;

/**
 * The outage demo: the engine goes down, the card network stands in, the engine
 * catches up and must honour the network's approvals with the books still exact.
 */
class StandInTest extends PostgresTestBase {

    @Autowired
    CardNetworkGateway network;

    @Autowired
    EngineAvailability availability;

    @Autowired
    StandInQueue queue;

    @Autowired
    LiveEvents events;

    @Autowired
    ReusedPaymentIds reusedIds;

    @Autowired
    AuthorizationService engine;

    @Autowired
    ClearingService clearing;

    @Autowired
    HoldExpiryJob expiryJob;

    @Autowired
    LedgerService ledger;

    @Autowired
    CardNetworkSimulator simulator;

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
    void offlineEngineAnswers503() throws Exception {
        UUID card = newCard(newCompany(10_000), null).id();
        network.takeEngineDown();

        mvc.perform(post("/network/authorizations").contentType(APPLICATION_JSON).content("""
                        {"network_auth_id": "net_%s", "card_id": "%s", "amount_minor": 500, "currency": "USD",
                         "merchant": {"name": "Cafe", "mcc": "5812", "country": "US"}}
                        """.formatted(UUID.randomUUID(), card)))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.error.code").value("issuer_unavailable"));
    }

    @Test
    void networkDecidesAloneThenTheEngineCatchesUp() {
        UUID company = newCompany(4_000); // $40
        Card plain = newCard(company, null);
        Card frozen = newCard(company, null);
        cardService.changeStatus(frozen.id(), CardStatus.FROZEN);
        long exposureBefore = exposureBalance();

        network.takeEngineDown();
        NetworkResult dinner = network.send(swipe(plain.id(), 10_000, "5812"));   // $100: network approves
        NetworkResult snack = network.send(swipe(frozen.id(), 2_000, "5411"));    // frozen card: network can't tell
        NetworkResult flight = network.send(swipe(plain.id(), 20_000, "4511"));   // $200: over the stand-in limit
        NetworkResult casino = network.send(swipe(plain.id(), 1_000, "7995"));    // gambling: never in stand-in

        assertThat(dinner.engineResponse()).isNull();
        assertThat(dinner.approved()).isTrue();
        assertThat(snack.approved()).isTrue();
        assertThat(flight.approved()).isFalse();
        assertThat(casino.approved()).isFalse();
        // Nothing has touched our books yet: the decisions are waiting in the network's queue
        assertThat(companyService.balance(company)).isEqualTo(new Balances(4_000, 0, "USD"));
        assertThat(network.queueSize()).isEqualTo(4);

        Reconciliation report = network.bringEngineBack().report();

        assertThat(report.synced()).isEqualTo(4);
        assertThat(report.approvedByNetwork()).isEqualTo(2);
        assertThat(report.declinedByNetwork()).isEqualTo(2);
        assertThat(report.engineWouldHaveDeclined()).isEqualTo(2);
        assertThat(report.wouldHaveDeclinedFor()).containsEntry("insufficient_funds", 1).containsEntry("card_frozen", 1);
        assertThat(report.engineAgreed()).isEqualTo(2); // both declines: we'd have declined too
        // $100 dinner: company had $40, so $60 fronted. $20 snack: company had $0 left, all fronted.
        assertThat(report.frontedMinor()).isEqualTo(8_000);
        assertThat(companyService.balance(company)).isEqualTo(new Balances(0, 12_000, "USD"));
        assertThat(exposureBalance() - exposureBefore).isEqualTo(-8_000);
        assertThat(ledger.health().healthy()).isTrue();
        assertThat(network.queueSize()).isZero();
    }

    @Test
    void cancellingAStandInSwipeReturnsFrontedMoneyToTheIssuer() {
        UUID company = newCompany(4_000);
        UUID card = newCard(company, null).id();
        long exposureBefore = exposureBalance();

        UUID auth = standInApproved(card, 10_000);
        clearing.reverse(auth);

        assertThat(companyService.balance(company)).isEqualTo(new Balances(4_000, 0, "USD"));
        assertThat(exposureBalance()).isEqualTo(exposureBefore); // all $60 fronted came back
    }

    @Test
    void chargingAStandInSwipeLeavesTheFrontedMoneyAsDebt() {
        UUID company = newCompany(4_000);
        UUID card = newCard(company, null).id();
        long exposureBefore = exposureBalance();

        UUID auth = standInApproved(card, 10_000);
        clearing.capture(auth, "cap_" + UUID.randomUUID(), 10_000, true);

        assertThat(companyService.balance(company)).isEqualTo(new Balances(0, 0, "USD"));
        assertThat(exposureBalance() - exposureBefore).isEqualTo(-6_000); // the company owes the issuer $60
        assertThat(ledger.health().healthy()).isTrue();
    }

    @Test
    void partialChargeThenExpiry() {
        UUID company = newCompany(4_000);
        UUID card = newCard(company, null).id();
        long exposureBefore = exposureBalance();
        UUID auth = standInApproved(card, 10_000); // $40 covered + $60 fronted

        clearing.capture(auth, "cap_" + UUID.randomUUID(), 3_000, false); // $30 charged: uses fronted money first
        jdbc.update("UPDATE authorizations SET expires_at = now() - interval '1 minute' WHERE id = ?", auth);
        expiryJob.releaseExpiredHolds(); // $70 left: $30 fronted back to the issuer, $40 back to the company

        assertThat(companyService.balance(company)).isEqualTo(new Balances(4_000, 0, "USD"));
        assertThat(exposureBalance() - exposureBefore).isEqualTo(-3_000);
        assertThat(jdbc.queryForObject("SELECT uncovered_minor FROM authorizations WHERE id = ?", Long.class, auth))
                .isEqualTo(0L);
        assertThat(ledger.health().healthy()).isTrue();
    }

    @Test
    void sameAdviceTwiceIsRecordedOnce() {
        UUID card = newCard(newCompany(10_000), null).id();
        StandInAdvice advice = new StandInAdvice(swipe(card, 2_500, "5812"), true, null);

        AdviceResult first = engine.recordAdvice(advice);
        AdviceResult again = engine.recordAdvice(advice);

        assertThat(again).isEqualTo(first);
        assertThat(first.engineAgrees()).isTrue();
        Integer rows = jdbc.queryForObject("SELECT count(*) FROM authorizations WHERE network_auth_id = ?",
                Integer.class, advice.request().networkAuthId());
        assertThat(rows).isEqualTo(1);
    }

    @Test
    void sameSwipeTwiceDuringTheOutageIsQueuedOnce() {
        UUID card = newCard(newCompany(10_000), null).id();
        AuthorizationRequest request = swipe(card, 1_000, "5812");
        network.takeEngineDown();

        network.send(request);
        network.send(request);

        assertThat(network.queueSize()).isEqualTo(1);
    }

    /** A new gateway has none of the old one's memory, just like a server that was restarted. */
    @Test
    void approvalsFromBeforeACrashAreRecordedAfterTheRestart() {
        UUID company = newCompany(10_000);
        AuthorizationRequest request = swipe(newCard(company, null).id(), 6_000, "5812");
        network.takeEngineDown();
        assertThat(network.send(request).approved()).isTrue();

        availability.bringOnline(); // a restarted server starts out online
        CardNetworkGateway restarted = new CardNetworkGateway(engine, availability, events, queue, reusedIds);
        restarted.recoverAfterRestart();
        restarted.recoverAfterRestart(); // and crashing during recovery changes nothing

        assertThat(companyService.balance(company)).isEqualTo(new Balances(4_000, 6_000, "USD"));
        assertThat(restarted.queueSize()).isZero();
        assertThat(restarted.status().lastReconciliation().synced()).isEqualTo(1);
        assertThat(ledger.health().healthy()).isTrue();
    }

    @Test
    void aCrashBetweenRecordingAndTickingOffDoesNotHoldTheMoneyTwice() {
        UUID company = newCompany(10_000);
        AuthorizationRequest request = swipe(newCard(company, null).id(), 6_000, "5812");
        network.takeEngineDown();
        network.send(request);
        engine.recordAdvice(new StandInAdvice(request, true, null)); // recorded, then the server died

        network.bringEngineBack();

        assertThat(companyService.balance(company)).isEqualTo(new Balances(4_000, 6_000, "USD"));
        assertThat(network.queueSize()).isZero();
    }

    @Test
    void aTemporaryFailureStaysQueuedAndIsRetried() {
        UUID company = newCompany(10_000);
        AuthorizationRequest request = swipe(newCard(company, null).id(), 6_000, "5812");
        network.takeEngineDown();
        network.send(request);
        jdbc.execute("ALTER TABLE authorizations ADD CONSTRAINT broken CHECK (network_auth_id <> '"
                + request.networkAuthId() + "')");
        try {
            assertThat(network.bringEngineBack().report().synced()).isZero();
            assertThat(network.queueSize()).isEqualTo(1);
            assertThat(companyService.balance(company)).isEqualTo(new Balances(10_000, 0, "USD")); // all or nothing
        } finally {
            jdbc.execute("ALTER TABLE authorizations DROP CONSTRAINT broken");
        }

        network.catchUpOnLeftovers();

        assertThat(network.queueSize()).isZero();
        assertThat(companyService.balance(company)).isEqualTo(new Balances(4_000, 6_000, "USD"));
    }

    @Test
    void networkDeclineThatOurEngineWouldHaveApprovedIsALostSale() {
        UUID card = newCard(newCompany(1_000_000), null).id();
        network.takeEngineDown();
        network.send(swipe(card, 50_000, "4511")); // $500 flight: too big for stand-in

        Reconciliation report = network.bringEngineBack().report();

        assertThat(report.engineWouldHaveApproved()).isEqualTo(1);
        assertThat(report.mismatches()).hasSize(1);
        assertThat(report.mismatches().get(0).engineWouldApprove()).isTrue();
        assertThat(statusOfNetworkId(report.mismatches().get(0).networkAuthId())).isEqualTo("declined");
    }

    @Test
    void stressTestAndDoubleSwipeWaitForTheEngine() {
        network.takeEngineDown();

        assertThatThrownBy(() -> simulator.stress(10, 2)).isInstanceOf(ApiException.class)
                .hasMessageContaining("offline");
        assertThatThrownBy(() -> simulator.doubleSwipe(null)).isInstanceOf(ApiException.class);
    }

    @Test
    void engineStatusEndpoint() throws Exception {
        UUID card = newCard(newCompany(10_000), null).id();

        mvc.perform(put("/engine/status").contentType(APPLICATION_JSON).content("{\"online\": false}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.online").value(false))
                .andExpect(jsonPath("$.stand_in_limit_minor").value(15_000));
        network.send(swipe(card, 1_000, "5812"));
        mvc.perform(get("/engine/status"))
                .andExpect(jsonPath("$.queued_advices").value(1))
                .andExpect(jsonPath("$.offline_since").isNotEmpty());

        mvc.perform(put("/engine/status").contentType(APPLICATION_JSON).content("{\"online\": true}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.online").value(true))
                .andExpect(jsonPath("$.queued_advices").value(0))
                .andExpect(jsonPath("$.last_reconciliation.synced").value(1));
    }

    @Test
    void standInSwipesShowWhoDecidedOnTheDashboard() throws Exception {
        UUID card = newCard(newCompany(10_000), null).id();
        UUID auth = standInApproved(card, 1_500);

        mvc.perform(get("/authorizations/{id}", auth))
                .andExpect(jsonPath("$.decided_by").value("network_stand_in"))
                .andExpect(jsonPath("$.engine_would_approve").value(true))
                .andExpect(jsonPath("$.status").value(AuthStatus.APPROVED.dbValue()))
                .andExpect(jsonPath("$.rules_evaluated[-1:].rule").value(org.hamcrest.Matchers.contains("stand_in")));
    }

    @Test
    void standInDeclineIsRecordedWithItsOwnReason() {
        UUID card = newCard(newCompany(10_000), null).id();
        AdviceResult r = engine.recordAdvice(new StandInAdvice(swipe(card, 1_000, "7995"), false, "Gambling"));

        assertThat(r.standInApproved()).isFalse();
        assertThat(jdbc.queryForObject("SELECT decline_reason FROM authorizations WHERE id = ?", String.class,
                r.authorizationId())).isEqualTo(DeclineReason.STAND_IN_DECLINED.dbValue());
    }

    // ---- helpers ------------------------------------------------------

    /** Takes the engine down, has the network approve a swipe, brings it back. Returns the authorization id. */
    private UUID standInApproved(UUID cardId, long cents) {
        network.takeEngineDown();
        AuthorizationRequest request = swipe(cardId, cents, "5812");
        assertThat(network.send(request).approved()).isTrue();
        network.bringEngineBack();
        return jdbc.queryForObject("SELECT id FROM authorizations WHERE network_auth_id = ?", UUID.class,
                request.networkAuthId());
    }

    private long exposureBalance() {
        return jdbc.queryForObject("SELECT balance_minor FROM accounts WHERE kind = 'stand_in_exposure'", Long.class);
    }

    private String statusOfNetworkId(String networkAuthId) {
        return jdbc.queryForObject("SELECT status::text FROM authorizations WHERE network_auth_id = ?", String.class,
                networkAuthId);
    }
}
