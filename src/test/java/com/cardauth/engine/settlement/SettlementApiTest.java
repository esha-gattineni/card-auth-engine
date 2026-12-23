package com.cardauth.engine.settlement;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.http.MediaType.APPLICATION_JSON;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.cardauth.engine.authorization.AuthorizationService;
import com.cardauth.engine.authorization.ClearingService;
import com.cardauth.engine.disputes.DisputeService;
import com.cardauth.engine.settlement.SettlementRun.SettlementBreak;
import com.cardauth.engine.support.PostgresTestBase;
import java.time.LocalDate;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;

/** Each test puts its charges on its own day in the past, so other tests' charges don't get in the way. */
class SettlementApiTest extends PostgresTestBase {

    static int nextDay = 1;

    @Autowired
    SettlementService settlement;

    @Autowired
    AuthorizationService authorizations;

    @Autowired
    ClearingService clearing;

    @Autowired
    DisputeService disputes;

    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    MockMvc mvc;

    LocalDate day;

    @BeforeEach
    void aDayWithThreeChargesARefundAndAChargeback() {
        day = LocalDate.of(2020, 1, 1).plusDays(nextDay++);
        UUID company = newCompany(100_000);
        UUID card = newCard(company, null).id();
        UUID auth = null;
        for (long cents : new long[] {1_000, 2_000, 3_000}) {
            auth = authorizations.authorize(swipe(card, cents, "5812")).authorizationId();
            String id = "cap_" + UUID.randomUUID();
            clearing.capture(auth, id, cents, true);
            jdbc.update("UPDATE captures SET created_at = ?::date + interval '10 hours' WHERE network_capture_id = ?",
                    day.toString(), id);
        }
        String refund = "ref_" + UUID.randomUUID();
        clearing.refund(auth, refund, 500);
        jdbc.update("UPDATE refunds SET created_at = ?::date + interval '11 hours' WHERE network_refund_id = ?",
                day.toString(), refund);
        UUID dispute = disputes.open(auth, 700L, "duplicate", null).id();
        disputes.decide(dispute, true);
        jdbc.update("UPDATE disputes SET resolved_at = ?::date + interval '12 hours' WHERE id = ?", day.toString(), dispute);
    }

    @Test
    void aCorrectFileMatchesCompletely() {
        SettlementRun run = settlement.process(settlement.simulateFile(day, false));

        assertThat(run.matched()).isEqualTo(5);
        assertThat(run.breaks()).isEmpty();
        assertThat(run.fileTotalMinor()).isEqualTo(6_000 - 500 - 700).isEqualTo(run.ourTotalMinor());
    }

    @Test
    void everyPlantedMistakeIsFound() {
        SettlementRun run = settlement.process(settlement.simulateFile(day, true));

        assertThat(run.breaks()).extracting(SettlementBreak::kind).containsExactlyInAnyOrder(
                "missing_from_file", "missing_from_ledger", "amount_mismatch", "duplicate_in_file");
        assertThat(run.matched()).isEqualTo(3);
        assertThat(run.openBreaks()).isEqualTo(4);
    }

    @Test
    void theSameFileTwiceIsProcessedOnce() {
        String file = settlement.simulateFile(day, true);
        assertThat(settlement.process(file)).isEqualTo(settlement.process(file));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM settlement_runs WHERE business_date = ?::date",
                Integer.class, day.toString())).isEqualTo(1);
    }

    @Test
    void breaksAreResolvedByAPersonOnceOverHttp() throws Exception {
        String file = mvc.perform(get("/simulator/settlement-file").param("date", day.toString())
                        .param("with_mistakes", "true"))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        mvc.perform(post("/settlement/files").contentType("text/csv").content(file))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.business_date").value(day.toString()))
                .andExpect(jsonPath("$.open_breaks").value(4));

        UUID breakId = settlement.process(file).breaks().getFirst().id();
        String body = "{\"by\": \"Maya\", \"resolution\": \"Network confirmed, fixed in tomorrow's file\"}";
        mvc.perform(post("/settlement/breaks/{id}/resolve", breakId).contentType(APPLICATION_JSON).content(body))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.open_breaks").value(3));
        mvc.perform(post("/settlement/breaks/{id}/resolve", breakId).contentType(APPLICATION_JSON).content(body))
                .andExpect(status().isConflict());
    }

    @Test
    void aTruncatedFileIsRejectedOverHttp() throws Exception {
        String file = settlement.simulateFile(day, false);
        String cut = file.substring(0, file.indexOf("TRAILER"));
        mvc.perform(post("/settlement/files").contentType("text/csv").content(cut))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error.code").value("invalid_settlement_file"));
    }

    @Test
    void aFutureDayHasNoFile() throws Exception {
        mvc.perform(get("/simulator/settlement-file").param("date", "2999-01-01"))
                .andExpect(status().isUnprocessableEntity());
    }
}
