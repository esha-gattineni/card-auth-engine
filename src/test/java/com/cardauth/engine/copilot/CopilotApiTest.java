package com.cardauth.engine.copilot;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.http.MediaType.APPLICATION_JSON;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.cardauth.engine.authorization.AuthorizationResponse;
import com.cardauth.engine.authorization.AuthorizationService;
import com.cardauth.engine.card.Card;
import com.cardauth.engine.card.CardControls;
import com.cardauth.engine.support.CopilotTestBase;
import com.cardauth.engine.support.FakeCopilot;
import com.jayway.jsonpath.JsonPath;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.web.servlet.MockMvc;

class CopilotApiTest extends CopilotTestBase {

    static final String PARSE = "/api/v1/cards/rules/parse";
    static final String EXPLAIN = "/api/v1/cards/decisions/explain";

    @Autowired
    MockMvc mvc;

    @Autowired
    AuthorizationService authorizationService;

    @Test
    void statusSaysEnabled() throws Exception {
        mvc.perform(get("/copilot")).andExpect(status().isOk()).andExpect(jsonPath("$.enabled").value(true));
    }

    @Test
    void draftsControlsFromPlainEnglishWithoutSavingThem() throws Exception {
        Card card = newCard(newCompany(10_000), new CardControls(5_000L, null, null, List.of("7995")));
        FakeCopilot.reply(PARSE, 200, """
                {"controls": {"per_txn_limit_minor": null, "monthly_limit_minor": 30000,
                              "allowed_mccs": ["5734", "5817"], "blocked_mccs": null},
                 "summary": "Software only, up to $300 a month.",
                 "unsupported": ["weekdays only"], "assumptions": [], %s}
                """.formatted(FakeCopilot.meta("claude")));

        mvc.perform(post("/cards/{id}/controls/draft", card.id()).contentType(APPLICATION_JSON)
                        .content("{\"text\": \"Up to $300 a month on software, weekdays only\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.controls.monthly_limit_minor").value(30000))
                .andExpect(jsonPath("$.controls.allowed_mccs[1]").value("5817"))
                .andExpect(jsonPath("$.unsupported[0]").value("weekdays only"))
                .andExpect(jsonPath("$.model_used").value("claude"))
                .andExpect(jsonPath("$.routing.reason").exists())
                .andExpect(jsonPath("$.usage.cost_usd").value(0.00021));

        String sent = FakeCopilot.received(PARSE);
        assertThat((String) JsonPath.read(sent, "$.currency")).isEqualTo("USD");
        assertThat((Integer) JsonPath.read(sent, "$.current_controls.per_txn_limit_minor")).isEqualTo(5000);
        assertThat(FakeCopilot.received(PARSE + "#auth")).isEqualTo("Bearer test-key");
        // Not saved: the card keeps its old rules until an admin saves the draft
        assertThat(cardService.get(card.id()).controls().perTxnLimitMinor()).isEqualTo(5_000L);
    }

    @Test
    void aDraftTheEngineWouldRejectIsABadGateway() throws Exception {
        Card card = newCard(newCompany(0), null);
        FakeCopilot.reply(PARSE, 200, """
                {"controls": {"allowed_mccs": ["software"]}, "summary": "x", %s}
                """.formatted(FakeCopilot.meta("claude")));

        mvc.perform(post("/cards/{id}/controls/draft", card.id()).contentType(APPLICATION_JSON)
                        .content("{\"text\": \"software only\"}"))
                .andExpect(status().isBadGateway())
                .andExpect(jsonPath("$.error.code").value("copilot_failed"));
    }

    @Test
    void noModelAvailableIsServiceUnavailable() throws Exception {
        Card card = newCard(newCompany(0), null);
        FakeCopilot.reply(PARSE, 503, "{\"detail\": \"No LLM provider is configured\"}");

        mvc.perform(post("/cards/{id}/controls/draft", card.id()).contentType(APPLICATION_JSON)
                        .content("{\"text\": \"block bars\"}"))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.error.code").value("copilot_unavailable"))
                .andExpect(jsonPath("$.error.message").value(org.hamcrest.Matchers.containsString("No LLM provider")));
    }

    @Test
    void explainsADeclineFromTheRulesThatRan() throws Exception {
        Card card = newCard(newCompany(10_000), new CardControls(2_000L, null, null, null));
        AuthorizationResponse declined = authorizationService.authorize(swipe(card.id(), 4_900, "5817"));
        FakeCopilot.reply(EXPLAIN, 200, """
                {"headline": "Over your per-purchase limit",
                 "explanation": "This card allows up to $20.00 per purchase, and this was $49.00.",
                 "next_steps": ["Ask your admin to raise the limit"], %s}
                """.formatted(FakeCopilot.meta("claude")));

        mvc.perform(post("/authorizations/{id}/explanation", declined.authorizationId())
                        .contentType(APPLICATION_JSON).content("{\"audience\": \"admin\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.headline").value("Over your per-purchase limit"))
                .andExpect(jsonPath("$.next_steps[0]").exists());

        String sent = FakeCopilot.received(EXPLAIN);
        assertThat((String) JsonPath.read(sent, "$.decline_reason")).isEqualTo("over_transaction_limit");
        assertThat((String) JsonPath.read(sent, "$.audience")).isEqualTo("admin");
        assertThat((String) JsonPath.read(sent, "$.rules_evaluated[-1].rule")).isEqualTo("per_purchase_limit");
    }

    @Test
    void unknownAuthorizationIs404() throws Exception {
        mvc.perform(post("/authorizations/{id}/explanation", UUID.randomUUID()))
                .andExpect(status().isNotFound());
    }
}
