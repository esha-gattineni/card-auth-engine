package com.cardauth.engine.statements;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.cardauth.engine.authorization.AuthorizationService;
import com.cardauth.engine.authorization.ClearingService;
import com.cardauth.engine.disputes.DisputeService;
import com.cardauth.engine.payments.BankPaymentService;
import com.cardauth.engine.statements.Statement.Line;
import com.cardauth.engine.support.PostgresTestBase;
import java.time.YearMonth;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.web.servlet.MockMvc;

class StatementTest extends PostgresTestBase {

    @Autowired
    StatementService statements;

    @Autowired
    AuthorizationService authorizations;

    @Autowired
    ClearingService clearing;

    @Autowired
    DisputeService disputes;

    @Autowired
    BankPaymentService payments;

    @Autowired
    MockMvc mvc;

    final YearMonth thisMonth = YearMonth.now(ZoneOffset.UTC);
    UUID company;

    @BeforeEach
    void aBusyMonth() {
        company = newCompany(100_000);
        UUID card = newCard(company, null).id();
        UUID dinner = authorizations.authorize(swipeAt(card, 5_000, "5812", "=Nopa, \"SF\"")).authorizationId();
        clearing.capture(dinner, "cap_" + UUID.randomUUID(), 6_000, true);
        clearing.refund(dinner, "ref_" + UUID.randomUUID(), 1_000);
        disputes.open(dinner, 2_000L, "wrong_amount", null);
        authorizations.authorize(swipe(card, 7_000, "5812")); // still only a hold
        UUID payee = payments.addPayee(company, "Landlord", "021000021", "12345678").id();
        payments.create(company, payee, 30_000, "Rent", "Maya");
    }

    @Test
    void addsUpToTheLedger() {
        Statement s = statements.statement(company, thisMonth);

        assertThat(s.openingMinor()).isZero();
        assertThat(s.moneyInMinor()).isEqualTo(100_000 + 1_000 + 2_000);
        assertThat(s.moneyOutMinor()).isEqualTo(6_000 + 30_000);
        assertThat(s.closingMinor()).isEqualTo(67_000);
        assertThat(s.matchesLedger()).isTrue();
        assertThat(s.firstMonth()).isEqualTo(thisMonth.toString());
    }

    @Test
    void holdsDontShowAndTheBalanceRuns() {
        List<Line> newestFirst = statements.statement(company, thisMonth).lines();

        assertThat(newestFirst).extracting(Line::kind)
                .containsExactly("payment", "dispute_credit", "refund", "capture", "funding");
        assertThat(newestFirst).extracting(Line::balanceMinor)
                .containsExactly(67_000L, 97_000L, 95_000L, 94_000L, 100_000L);
        assertThat(newestFirst.getFirst().detail()).isEqualTo("Account 5678, Rent");
    }

    @Test
    void cardSpendIsGroupedByCategory() {
        assertThat(statements.statement(company, thisMonth).cardSpend())
                .containsExactly(new Statement.CategorySpend("5812", 6_000, 1));
    }

    @Test
    void anEarlierMonthIsEmptyButStillCorrect() {
        Statement s = statements.statement(company, thisMonth.minusMonths(1));
        assertThat(s.lines()).isEmpty();
        assertThat(s.closingMinor()).isZero();
        assertThat(s.matchesLedger()).isTrue();
    }

    @Test
    void csvCantRunFormulasInASpreadsheet() throws Exception {
        mvc.perform(get("/companies/{id}/statement.csv", company))
                .andExpect(status().isOk())
                .andExpect(header().string("Content-Disposition", containsString("statement-" + thisMonth + ".csv")))
                .andExpect(content().string(containsString("\"'=Nopa, \"\"SF\"\"\"")))
                .andExpect(content().string(containsString("Closing balance,,,670.00")));
    }

    @Test
    void amountsAreWrittenExactly() {
        assertThat(StatementService.decimal(-5)).isEqualTo("-0.05");
        assertThat(StatementService.decimal(123_456)).isEqualTo("1234.56");
    }

    @Test
    void overHttp() throws Exception {
        mvc.perform(get("/companies/{id}/statement", company).param("month", thisMonth.toString()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.matches_ledger").value(true))
                .andExpect(jsonPath("$.month").value(thisMonth.toString()));
        mvc.perform(get("/companies/{id}/statement", company).param("month", "nope")).andExpect(status().isBadRequest());
        mvc.perform(get("/companies/{id}/statement", company).param("month", "2999-01"))
                .andExpect(status().isUnprocessableEntity());
        mvc.perform(get("/companies/{id}/statement", UUID.randomUUID())).andExpect(status().isNotFound());
    }
}
