package com.cardauth.engine.disputes;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.http.MediaType.APPLICATION_JSON;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.cardauth.engine.authorization.AuthorizationService;
import com.cardauth.engine.authorization.ClearingService;
import com.cardauth.engine.card.CardStatus;
import com.cardauth.engine.error.ApiException;
import com.cardauth.engine.ledger.LedgerService;
import com.cardauth.engine.support.PostgresTestBase;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;

class DisputeTest extends PostgresTestBase {

    @Autowired
    DisputeService disputes;

    @Autowired
    AuthorizationService authorizations;

    @Autowired
    ClearingService clearing;

    @Autowired
    LedgerService ledger;

    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    MockMvc mvc;

    UUID company;
    UUID cardId;
    UUID charge;

    @BeforeEach
    void companyWith100DollarsAndA60DollarCharge() {
        company = newCompany(10_000);
        cardId = newCard(company, null).id();
        charge = charge(6_000);
    }

    UUID charge(long cents) {
        UUID auth = authorizations.authorize(swipe(cardId, cents, "5812")).authorizationId();
        clearing.capture(auth, "cap_" + UUID.randomUUID(), cents, true);
        return auth;
    }

    long available() {
        return companyService.balance(company).availableMinor();
    }

    @Test
    void openingADisputeGivesTheMoneyBackStraightAway() {
        Dispute d = disputes.open(charge, null, "not_received", "Never arrived");

        assertThat(d.status()).isEqualTo("waiting_for_merchant");
        assertThat(d.amountMinor()).isEqualTo(6_000);
        assertThat(available()).isEqualTo(10_000);
    }

    @Test
    void winningKeepsTheCreditAndTheMerchantPays() {
        long merchantsBefore = ledger.summary().networkSettlementMinor();
        long creditsBefore = ledger.summary().disputeCreditsMinor();
        Dispute d = disputes.open(charge, null, "not_received", null);
        disputes.submitEvidence(d.id(), "Signed for at the door");

        assertThat(disputes.decide(d.id(), true).status()).isEqualTo("won");

        assertThat(available()).isEqualTo(10_000);
        assertThat(ledger.summary().networkSettlementMinor()).isEqualTo(merchantsBefore - 6_000);
        assertThat(ledger.summary().disputeCreditsMinor()).isEqualTo(creditsBefore); // the bank is even again
        assertThat(ledger.health().healthy()).isTrue();
    }

    @Test
    void losingTakesTheCreditBack() {
        Dispute d = disputes.open(charge, null, "duplicate", null);

        Dispute lost = disputes.decide(d.id(), false);

        assertThat(lost.status()).isEqualTo("lost");
        assertThat(lost.unrecoveredMinor()).isZero();
        assertThat(available()).isEqualTo(4_000);
    }

    @Test
    void losingAfterSpendingTheCreditLeavesTheRestWithTheBank() {
        long creditsBefore = ledger.summary().disputeCreditsMinor();
        Dispute d = disputes.open(charge, null, "duplicate", null); // back to $100
        charge(9_000);                                              // spends $90 of it

        Dispute lost = disputes.decide(d.id(), false);

        assertThat(lost.unrecoveredMinor()).isEqualTo(5_000);
        assertThat(available()).isZero(); // never negative
        assertThat(ledger.summary().disputeCreditsMinor()).isEqualTo(creditsBefore - 5_000);
        assertThat(ledger.health().healthy()).isTrue();
    }

    @Test
    void losingWithNothingLeftStillCloses() {
        Dispute d = disputes.open(charge, null, "duplicate", null);
        charge(10_000);

        assertThat(disputes.decide(d.id(), false).unrecoveredMinor()).isEqualTo(6_000);
        assertThat(available()).isZero();
    }

    @Test
    void aSilentMerchantLosesAtTheDeadline() {
        Dispute silent = disputes.open(charge, 1_000L, "not_received", null);
        Dispute answered = disputes.open(charge, 1_000L, "not_received", null);
        disputes.submitEvidence(answered.id(), "Here is the receipt");
        jdbc.update("UPDATE disputes SET respond_by = now() - interval '1 minute' WHERE company_id = ?", company);

        disputes.closePastDeadline();

        assertThat(disputes.get(silent.id()).status()).isEqualTo("won");
        assertThat(disputes.get(answered.id()).status()).isEqualTo("under_review");
    }

    @Test
    void theSameMoneyCantBeDisputedTwice() {
        Dispute first = disputes.open(charge, 4_000L, "wrong_amount", null);
        assertThatThrownBy(() -> disputes.open(charge, 2_001L, "wrong_amount", null))
                .isInstanceOf(ApiException.class).hasMessageContaining("20.00");
        disputes.decide(first.id(), false);

        disputes.open(charge, 2_000L, "wrong_amount", null);
        assertThatThrownBy(() -> disputes.open(charge, null, "wrong_amount", null)) // a lost dispute is final
                .isInstanceOf(ApiException.class).hasMessageContaining("already");
    }

    @Test
    void theSameMoneyCantBeBothDisputedAndRefunded() {
        disputes.open(charge, 4_000L, "wrong_amount", null);

        assertThatThrownBy(() -> clearing.refund(charge, "ref_" + UUID.randomUUID(), 2_001))
                .isInstanceOf(ApiException.class).hasMessageContaining("disputed");
        clearing.refund(charge, "ref_" + UUID.randomUUID(), 2_000);

        assertThat(available()).isEqualTo(10_000);
    }

    @Test
    void aRefundAndADisputeAtTheSameInstantGiveTheMoneyBackOnce() throws Exception {
        for (int round = 0; round < 5; round++) {
            UUID c = charge(500);
            long before = available();
            CountDownLatch go = new CountDownLatch(1);
            AtomicInteger succeeded = new AtomicInteger();
            ExecutorService pool = Executors.newFixedThreadPool(2);
            try {
                List<Runnable> work = List.of(
                        () -> clearing.refund(c, "ref_" + UUID.randomUUID(), 500),
                        () -> disputes.open(c, null, "duplicate", null));
                List<? extends Future<?>> futures = work.stream().map(w -> pool.submit(() -> {
                    go.await();
                    try {
                        w.run();
                        succeeded.incrementAndGet();
                    } catch (ApiException expected) {
                        // the other one got there first
                    }
                    return null;
                })).toList();
                go.countDown();
                for (Future<?> f : futures) {
                    f.get();
                }
            } finally {
                pool.shutdownNow();
            }
            assertThat(succeeded.get()).isEqualTo(1);
            assertThat(available()).isEqualTo(before + 500);
        }
    }

    @Test
    void onlyChargedSwipesCanBeDisputed() {
        UUID onHold = authorizations.authorize(swipe(cardId, 1_000, "5812")).authorizationId();
        assertThatThrownBy(() -> disputes.open(onHold, null, "fraud", null))
                .isInstanceOf(ApiException.class).hasMessageContaining("Nothing was charged");
    }

    @Test
    void oldChargesCantBeDisputed() {
        jdbc.update("UPDATE authorizations SET created_at = now() - interval '121 days' WHERE id = ?", charge);
        assertThatThrownBy(() -> disputes.open(charge, null, "duplicate", null))
                .isInstanceOf(ApiException.class).hasMessageContaining("120 days");
    }

    @Test
    void aFraudDisputeFreezesTheCard() {
        disputes.open(charge, 1_000L, "duplicate", null);
        assertThat(cardService.get(cardId).status()).isEqualTo(CardStatus.ACTIVE);

        disputes.open(charge, 1_000L, "fraud", null);
        assertThat(cardService.get(cardId).status()).isEqualTo(CardStatus.FROZEN);
    }

    @Test
    void aDecidedDisputeStaysDecided() {
        Dispute d = disputes.open(charge, null, "duplicate", null);
        disputes.decide(d.id(), true);

        assertThatThrownBy(() -> disputes.decide(d.id(), false)).isInstanceOf(ApiException.class);
        assertThatThrownBy(() -> disputes.submitEvidence(d.id(), "Late")).isInstanceOf(ApiException.class);
        assertThat(available()).isEqualTo(10_000);
    }

    @Test
    void wholeFlowOverHttp() throws Exception {
        mvc.perform(get("/companies/{id}/disputable-charges", company))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].authorization_id").value(charge.toString()))
                .andExpect(jsonPath("$[0].disputable_minor").value(6_000));
        mvc.perform(post("/authorizations/{id}/disputes", charge).contentType(APPLICATION_JSON)
                        .content("{\"reason\": \"because\"}"))
                .andExpect(status().isBadRequest());
        mvc.perform(post("/authorizations/{id}/disputes", charge).contentType(APPLICATION_JSON)
                        .content("{\"reason\": \"not_received\"}"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.status").value("waiting_for_merchant"));
        mvc.perform(get("/companies/{id}/disputable-charges", company))
                .andExpect(jsonPath("$.length()").value(0));

        UUID id = disputes.list(company, 10).getFirst().id();
        mvc.perform(post("/network/disputes/{id}/evidence", id).contentType(APPLICATION_JSON)
                        .content("{\"evidence\": \"Tracking number 123\"}"))
                .andExpect(jsonPath("$.status").value("under_review"));
        mvc.perform(post("/network/disputes/{id}/decision", id).contentType(APPLICATION_JSON)
                        .content("{\"outcome\": \"won\"}"))
                .andExpect(jsonPath("$.status").value("won"));
    }
}
