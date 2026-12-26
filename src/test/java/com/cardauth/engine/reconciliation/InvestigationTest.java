package com.cardauth.engine.reconciliation;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.http.MediaType.APPLICATION_JSON;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.cardauth.engine.authorization.AuthorizationService;
import com.cardauth.engine.reconciliation.ReconciliationRun.Discrepancy;
import com.cardauth.engine.support.PostgresTestBase;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import org.hamcrest.Matchers;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

/** What the AI may read, what it can't do, and how its answers are saved. The AI itself is a small fake server here. */
class InvestigationTest extends PostgresTestBase {

    private static final String KEY = "test-investigator-key";
    private static final String GOOD = """
            {"cause": "sent_twice", "summary": "The network sent it twice.", "recommendation": "note_only",
             "evidence": [{"id": "network:1", "says": "The first one"}], "model": "fake", "input_tokens": 10, "output_tokens": 5}
            """;

    private static final AtomicInteger calls = new AtomicInteger();
    private static volatile String answer;
    private static HttpServer ai;

    @DynamicPropertySource
    static void fakeInvestigator(DynamicPropertyRegistry properties) throws IOException {
        ai = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
        ai.createContext("/investigate", exchange -> {
            calls.incrementAndGet();
            boolean known = ("Bearer " + KEY).equals(exchange.getRequestHeaders().getFirst("Authorization"));
            byte[] body = answer.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(known ? 200 : 401, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        ai.start();
        properties.add("app.investigator.url", () -> "http://localhost:" + ai.getAddress().getPort());
        properties.add("app.investigator.key", () -> KEY);
        properties.add("app.investigator.daily-limit", () -> 3);
    }

    @AfterAll
    static void stop() {
        ai.stop(0);
    }

    @Autowired
    ExampleCases examples;

    @Autowired
    AuthorizationService authorizations;

    @Autowired
    ReconciliationService reconciliation;

    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    MockMvc mvc;

    String tag;
    ReconciliationRun run;

    @BeforeEach
    void theFiveCases() {
        jdbc.update("DELETE FROM investigations");
        calls.set(0);
        answer = GOOD;
        tag = UUID.randomUUID().toString().substring(0, 8);
        run = reconciliation.process(examples.create(tag));
    }

    // ---- what the AI may do -----------------------------------------------------

    @Test
    void theAisKeyCanReadEvidenceAndNothingElse() throws Exception {
        UUID id = find("twice").id();
        mvc.perform(get("/evidence/discrepancies/{id}", id).header("Authorization", "Bearer " + KEY))
                .andExpect(status().isOk());

        mvc.perform(post("/reconciliation/discrepancies/{id}/resolve", id).header("Authorization", "Bearer " + KEY)
                .contentType(APPLICATION_JSON).content("{\"note\": \"ok\", \"correct_books\": true}"))
                .andExpect(status().isForbidden());
        mvc.perform(post("/evidence/discrepancies/{id}", id).header("Authorization", "Bearer " + KEY))
                .andExpect(status().isForbidden());
        for (String path : new String[] {"/companies", "/reconciliation/runs", "/ledger/accounts", "/authorizations"}) {
            mvc.perform(get(path).header("Authorization", "Bearer " + KEY)).andExpect(status().isForbidden());
        }
    }

    // ---- evidence -----------------------------------------------------------------

    @Test
    void aRepeatedRecordShowsBothCopies() throws Exception {
        evidence("/evidence/network-records?id=clr-" + tag + "-twice")
                .andExpect(jsonPath("$.length()").value(2))
                .andExpect(jsonPath("$[0].id").value(Matchers.startsWith("network:")))
                .andExpect(jsonPath("$[1].amount_minor").value(6_000));
        evidence("/evidence/payment?network_auth_id=auth-" + tag + "-twice")
                .andExpect(jsonPath("$[0].id").value("payment:auth-" + tag + "-twice"))
                .andExpect(jsonPath("$[0].max_charge_minor").value(7_200))
                .andExpect(jsonPath("$[1].id").value("charge:clr-" + tag + "-twice"));
        evidence("/evidence/ledger?network_auth_id=auth-" + tag + "-twice")
                .andExpect(jsonPath("$[*].kind").value(Matchers.hasItems("auth_hold", "capture")));
    }

    @Test
    void evidenceLeavesOutWhoTheCardBelongsTo() throws Exception {
        evidence("/evidence/payment?network_auth_id=auth-" + tag + "-twice")
                .andExpect(content().string(Matchers.not(Matchers.containsString("Example Card"))));
    }

    /** The case says whether a correction would work, and it must agree with what really happens. */
    @Test
    void correctionPossibleMatchesWhatResolvingDoes() throws Exception {
        for (String name : new String[] {"missing", "unknown", "twice", "amount", "reversed"}) {
            Discrepancy d = find(name);
            boolean possible = evidence("/evidence/discrepancies/" + d.id()).andReturn().getResponse()
                    .getContentAsString().contains("\"correction_possible\":true");
            int status = mvc.perform(post("/reconciliation/discrepancies/{id}/resolve", d.id())
                            .contentType(APPLICATION_JSON).content("{\"note\": \"test\", \"correct_books\": true}"))
                    .andReturn().getResponse().getStatus();
            assertThat(status == 200).as(name).isEqualTo(possible);
        }
    }

    @Test
    void findsAChargeThatCameUnderAnotherPaymentId() throws Exception {
        long odd = 100_000 + Math.abs(tag.hashCode() % 90_000);
        UUID company = newCompany(odd);
        var swipe = swipe(newCard(company, null).id(), odd, "5812");
        authorizations.authorize(swipe);
        ReconciliationRun other = reconciliation.process("HEADER," + run.businessDate() + "," + run.cutoff() + "\nclr-" + tag
                + "-other,auth-" + tag + "-other," + odd + "\nTRAILER,1," + odd + "\n");
        Discrepancy unmatched = other.discrepancies().stream()
                .filter(d -> d.networkAuthId().equals("auth-" + tag + "-other")).findFirst().orElseThrow();

        evidence("/evidence/discrepancies/" + unmatched.id() + "/similar")
                .andExpect(jsonPath("$.length()").value(1))
                .andExpect(jsonPath("$[0].id").value("payment:" + swipe.networkAuthId()));
    }

    // ---- asking ---------------------------------------------------------------------

    @Test
    void theAnswerIsSavedAndAskingAgainDoesNotPayAgain() throws Exception {
        Discrepancy d = find("twice");
        long entries = count("ledger_transactions");
        for (int i = 0; i < 2; i++) {
            ask(d).andExpect(status().isOk())
                    .andExpect(jsonPath("$.recommendation").value("note_only"))
                    .andExpect(jsonPath("$.evidence[0].id").value("network:1"));
        }
        assertThat(calls).hasValue(1);
        mvc.perform(get("/reconciliation/runs/{id}/investigations", run.id()))
                .andExpect(jsonPath("$[0].discrepancy_id").value(d.id().toString()));
        mvc.perform(get("/reconciliation/investigator"))
                .andExpect(jsonPath("$.enabled").value(true)).andExpect(jsonPath("$.left_today").value(2));

        // Advice only: still open, and no money moved
        assertThat(find("twice").isResolved()).isFalse();
        assertThat(count("ledger_transactions")).isEqualTo(entries);
    }

    @Test
    void aBadAnswerIsNeverShownAndCanBeRetried() throws Exception {
        Discrepancy d = find("twice");
        answer = GOOD.replace("note_only", "move_the_money");
        ask(d).andExpect(status().isBadGateway()).andExpect(jsonPath("$.error.code").value("investigation_failed"));
        answer = GOOD;
        ask(d).andExpect(status().isOk());
    }

    @Test
    void stopsAtTheDailyLimit() throws Exception {
        for (String name : new String[] {"twice", "amount", "reversed"}) {
            ask(find(name)).andExpect(status().isOk());
        }
        ask(find("unknown")).andExpect(status().isTooManyRequests());
        assertThat(calls).hasValue(3);
    }

    @Test
    void doesNotInvestigateWhatIsAlreadyResolved() throws Exception {
        Discrepancy d = find("twice");
        mvc.perform(post("/reconciliation/discrepancies/{id}/resolve", d.id())
                .contentType(APPLICATION_JSON).content("{\"note\": \"done\"}")).andExpect(status().isOk());
        ask(d).andExpect(status().isConflict());
        assertThat(calls).hasValue(0);
    }

    // ---- helpers ----------------------------------------------------------------------

    private ResultActions ask(Discrepancy d) throws Exception {
        return mvc.perform(post("/reconciliation/discrepancies/{id}/investigate", d.id()));
    }

    private ResultActions evidence(String path) throws Exception {
        return mvc.perform(get(path).header("Authorization", "Bearer " + KEY)).andExpect(status().isOk());
    }

    private Discrepancy find(String name) {
        return reconciliation.get(run.id()).discrepancies().stream()
                .filter(d -> d.networkAuthId().equals("auth-" + tag + "-" + name)).findFirst().orElseThrow();
    }

    private long count(String table) {
        return jdbc.queryForObject("SELECT count(*) FROM " + table, Long.class);
    }
}
