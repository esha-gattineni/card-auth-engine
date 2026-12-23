package com.cardauth.engine.payments;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.http.MediaType.APPLICATION_JSON;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.cardauth.engine.authorization.AuthorizationService;
import com.cardauth.engine.error.ApiException;
import com.cardauth.engine.ledger.Balances;
import com.cardauth.engine.ledger.InsufficientFundsException;
import com.cardauth.engine.ledger.LedgerService;
import com.cardauth.engine.support.PostgresTestBase;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.stream.IntStream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;

/** Paying suppliers. The approval threshold is $1,000 (application.yml). */
class BankPaymentTest extends PostgresTestBase {

    @Autowired
    BankPaymentService payments;

    @Autowired
    AuthorizationService authorizations;

    @Autowired
    LedgerService ledger;

    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    MockMvc mvc;

    UUID company;
    UUID payee;

    @BeforeEach
    void companyWith5000Dollars() {
        company = newCompany(500_000);
        payee = payments.addPayee(company, "Office Landlord", "021000021", "123456789").id();
    }

    long available() {
        return companyService.balance(company).availableMinor();
    }

    BankPayment pay(long cents) {
        return payments.create(company, payee, cents, "Rent", "Maya");
    }

    void bankAnswers(UUID id) {
        jdbc.update("UPDATE bank_payments SET settle_after = now() - interval '1 second' WHERE id = ?", id);
        payments.settleDue();
    }

    @Test
    void smallPaymentGoesStraightOutAndSettles() {
        BankPayment p = pay(40_000);

        assertThat(p.status()).isEqualTo("processing");
        assertThat(p.needsApproval()).isFalse();
        assertThat(available()).isEqualTo(460_000);

        bankAnswers(p.id());

        assertThat(payments.get(p.id()).status()).isEqualTo("settled");
        assertThat(available()).isEqualTo(460_000);
        assertThat(ledger.health().healthy()).isTrue();
    }

    @Test
    void exactlyTheThresholdNeedsNoApproval() {
        assertThat(pay(100_000).needsApproval()).isFalse();
    }

    @Test
    void bigPaymentMovesNoMoneyUntilSomeoneElseApproves() {
        BankPayment p = pay(250_000);
        assertThat(p.status()).isEqualTo("pending_approval");
        assertThat(available()).isEqualTo(500_000);

        assertThatThrownBy(() -> payments.approve(p.id(), " maya ")) // same person, different spelling
                .isInstanceOf(ApiException.class).hasMessageContaining("someone else");
        assertThat(available()).isEqualTo(500_000);

        BankPayment approved = payments.approve(p.id(), "Leo");
        assertThat(approved.status()).isEqualTo("processing");
        assertThat(approved.decidedBy()).isEqualTo("Leo");
        assertThat(available()).isEqualTo(250_000);
    }

    @Test
    void theDatabaseItselfRefusesSelfApproval() {
        BankPayment p = pay(250_000);

        assertThatThrownBy(() -> jdbc.update(
                "UPDATE bank_payments SET status = 'processing', decided_by = 'MAYA' WHERE id = ?", p.id()))
                .isInstanceOf(DataIntegrityViolationException.class)
                .hasMessageContaining("approved_by_someone_else");
    }

    @Test
    void splittingABigPaymentStillNeedsApproval() {
        assertThat(pay(60_000).status()).isEqualTo("processing");
        assertThat(pay(60_000).status()).isEqualTo("pending_approval"); // $1,200 to one supplier in a day
    }

    @Test
    void splitPaymentsSentAtTheSameInstantCantSlipThrough() throws Exception {
        List<BankPayment> results = atOnce(4, () -> pay(60_000));

        assertThat(results).filteredOn(p -> p.status().equals("processing")).hasSize(1);
        assertThat(available()).isEqualTo(440_000);
    }

    @Test
    void twoApprovalsAtOnceSendTheMoneyOnce() throws Exception {
        BankPayment p = pay(200_000);

        List<String> outcomes = atOnce(2, () -> {
            try {
                return payments.approve(p.id(), "Leo").status();
            } catch (ApiException e) {
                return e.code();
            }
        });

        assertThat(outcomes).containsExactlyInAnyOrder("processing", "payment_not_pending");
        assertThat(available()).isEqualTo(300_000);
    }

    @Test
    void rejectedPaymentNeverMovesMoney() {
        BankPayment p = pay(250_000);

        assertThat(payments.reject(p.id(), "Leo").status()).isEqualTo("rejected");
        assertThatThrownBy(() -> payments.approve(p.id(), "Leo")).isInstanceOf(ApiException.class);
        assertThat(available()).isEqualTo(500_000);
    }

    @Test
    void approvingWithoutEnoughMoneyChangesNothing() {
        BankPayment p = pay(500_001);

        assertThatThrownBy(() -> payments.approve(p.id(), "Leo")).isInstanceOf(InsufficientFundsException.class);

        assertThat(payments.get(p.id()).status()).isEqualTo("pending_approval"); // can be approved after a top-up
        assertThat(available()).isEqualTo(500_000);
    }

    @Test
    void moneyHeldForSwipesCantBePaidOut() {
        UUID poor = newCompany(10_000);
        UUID supplier = payments.addPayee(poor, "Supplier", "021000021", "99991234").id();
        assertThat(authorizations.authorize(swipe(newCard(poor, null).id(), 4_000, "5812")).approved()).isTrue();

        assertThatThrownBy(() -> payments.create(poor, supplier, 6_001, null, "Maya"))
                .isInstanceOf(InsufficientFundsException.class);
        assertThat(payments.list(poor, 10)).isEmpty(); // nothing half-done
    }

    @Test
    void aClosedAccountBouncesAndTheMoneyComesBack() {
        UUID closed = payments.addPayee(company, "Closed Co", "021000021", "55550000").id();
        BankPayment p = payments.create(company, closed, 40_000, null, "Maya");

        bankAnswers(p.id());

        BankPayment after = payments.get(p.id());
        assertThat(after.status()).isEqualTo("returned");
        assertThat(after.returnCode()).isEqualTo("R03");
        assertThat(companyService.balance(company)).isEqualTo(new Balances(500_000, 0, "USD"));
    }

    @Test
    void aSettledPaymentCanStillBeReturnedButOnlyOnce() {
        BankPayment p = pay(40_000);
        bankAnswers(p.id());

        payments.returnPayment(p.id(), "R01");
        payments.returnPayment(p.id(), "R01");

        assertThat(available()).isEqualTo(500_000);
        assertThat(ledger.health().healthy()).isTrue();
    }

    @Test
    void anUnsentPaymentCantBeReturned() {
        BankPayment p = pay(250_000);
        assertThatThrownBy(() -> payments.returnPayment(p.id(), "R01")).isInstanceOf(ApiException.class);
    }

    @Test
    void anotherCompanysPayeeIsNotFound() {
        UUID other = newCompany(100_000);
        assertThatThrownBy(() -> payments.create(other, payee, 100, null, "Maya"))
                .isInstanceOf(ApiException.class).hasMessageContaining("No payee");
    }

    @Test
    void retryWithTheSameKeyPaysOnceOverHttp() throws Exception {
        String body = "{\"payee_id\": \"" + payee + "\", \"amount_minor\": 30000, \"created_by\": \"Maya\"}";
        for (int i = 0; i < 2; i++) {
            mvc.perform(post("/companies/{id}/bank-payments", company).contentType(APPLICATION_JSON)
                            .header("Idempotency-Key", "rent-january").content(body))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.status").value("processing"))
                    .andExpect(jsonPath("$.payee_account_last4").value("6789"));
        }
        mvc.perform(get("/companies/{id}/bank-payments", company))
                .andExpect(jsonPath("$.approval_above_minor").value(100_000))
                .andExpect(jsonPath("$.payments.length()").value(1));
        assertThat(available()).isEqualTo(470_000);
    }

    @Test
    void mistypedRoutingNumberIsRejectedOverHttp() throws Exception {
        mvc.perform(post("/companies/{id}/payees", company).contentType(APPLICATION_JSON)
                        .content("{\"name\": \"X\", \"routing_number\": \"021000022\", \"account_number\": \"12345678\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error.code").value("invalid_routing_number"));
    }

    private static <T> List<T> atOnce(int threads, Callable<T> work) throws Exception {
        CountDownLatch go = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        try {
            List<Future<T>> futures = IntStream.range(0, threads).mapToObj(i -> pool.submit(() -> {
                go.await();
                return work.call();
            })).toList();
            go.countDown();
            List<T> results = new java.util.ArrayList<>();
            for (Future<T> f : futures) {
                results.add(f.get());
            }
            return results;
        } finally {
            pool.shutdownNow();
        }
    }
}
