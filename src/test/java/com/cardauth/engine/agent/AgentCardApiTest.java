package com.cardauth.engine.agent;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.http.MediaType.APPLICATION_JSON;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.cardauth.engine.authorization.AuthorizationRepository;
import com.cardauth.engine.authorization.AuthorizationRequest;
import com.cardauth.engine.authorization.AuthorizationService;
import com.cardauth.engine.authorization.DeclineReason;
import com.cardauth.engine.support.CopilotTestBase;
import com.cardauth.engine.support.FakeCopilot;
import com.jayway.jsonpath.JsonPath;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

class AgentCardApiTest extends CopilotTestBase {

    static final String INTENT = "/api/v1/cards/agent-purchases/check-intent";

    @Autowired
    MockMvc mvc;

    @Autowired
    AuthorizationService authorizationService;

    @Autowired
    AuthorizationRepository authorizations;

    @Autowired
    JdbcClient jdbc;

    String createAgentCard(UUID company, String extra) throws Exception {
        String json = mvc.perform(post("/agent-cards").contentType(APPLICATION_JSON).content("""
                        {"company_id": "%s", "agent_name": "Design bot",
                         "purpose": "Buy one Figma Professional seat for the design team",
                         "budget_minor": 5000, "max_amount_minor": 2000,
                         "allowed_merchants": ["Figma"], "allowed_mccs": ["5817"] %s}
                        """.formatted(company, extra)))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.card.cardholder_name").value("Agent: Design bot"))
                .andExpect(jsonPath("$.card.controls.per_txn_limit_minor").value(2000))
                .andExpect(jsonPath("$.mandate.budget_minor").value(5000))
                .andExpect(jsonPath("$.mandate.mandate_hash").value(org.hamcrest.Matchers.matchesPattern("[0-9a-f]{64}")))
                .andReturn().getResponse().getContentAsString();
        return JsonPath.read(json, "$.card.id");
    }

    ResultActions buy(String cardId, String merchant, long cents, String description) throws Exception {
        return mvc.perform(post("/agent-cards/{id}/purchases", cardId).contentType(APPLICATION_JSON).content("""
                {"merchant": {"name": "%s", "mcc": "5817", "country": "US"},
                 "amount_minor": %d, "description": "%s"}
                """.formatted(merchant, cents, description)));
    }

    static void verdict(String verdict, String reason) {
        FakeCopilot.reply(INTENT, 200, """
                {"verdict": "%s", "reason": "%s", %s}
                """.formatted(verdict, reason, FakeCopilot.meta("claude")));
    }

    @Test
    void aPurchaseThatFitsTheMandateIsApprovedAndStampedWithItsHash() throws Exception {
        String card = createAgentCard(newCompany(100_000), "");
        verdict("consistent", "One Figma seat for the design team");

        String json = buy(card, "Figma", 1_500, "Figma Professional, 1 editor seat")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.approved").value(true))
                .andExpect(jsonPath("$.intent_verdict").value("consistent"))
                .andExpect(jsonPath("$.model_used").value("claude"))
                .andReturn().getResponse().getContentAsString();

        UUID authId = UUID.fromString(JsonPath.read(json, "$.authorization_id"));
        String hash = JsonPath.read(json, "$.mandate_hash");
        assertThat(jdbc.sql("SELECT mandate_hash FROM authorizations WHERE id = :id").param("id", authId)
                .query(String.class).single()).isEqualTo(hash);
        assertThat(authorizations.findView(authId).orElseThrow().rulesEvaluated().toString())
                .contains("agent_intent").contains("One Figma seat");

        String sent = FakeCopilot.received(INTENT);
        assertThat((String) JsonPath.read(sent, "$.mandate.purpose")).contains("Figma Professional seat");
        assertThat((String) JsonPath.read(sent, "$.purchase.description")).isEqualTo("Figma Professional, 1 editor seat");

        mvc.perform(get("/agent-cards/{id}/intents", card))
                .andExpect(jsonPath("$[0].verdict").value("consistent"))
                .andExpect(jsonPath("$[0].authorization_id").value(authId.toString()));
    }

    @Test
    void aPurchaseOutsideThePurposeIsDeclinedWithTheCopilotsReason() throws Exception {
        String card = createAgentCard(newCompany(100_000), "");
        verdict("inconsistent", "Gift cards are not a design tool seat");

        buy(card, "Figma", 1_500, "Figma gift card for my friend")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.approved").value(false))
                .andExpect(jsonPath("$.decline_reason").value("outside_agent_mandate"))
                .andExpect(jsonPath("$.intent_reason").value("Gift cards are not a design tool seat"));
    }

    @Test
    void deterministicRulesStillApplyAfterAConsistentVerdict() throws Exception {
        String card = createAgentCard(newCompany(100_000), "");
        verdict("consistent", "Looks fine");

        buy(card, "Canva", 1_500, "Canva Pro seat").andExpect(jsonPath("$.decline_reason").value("outside_agent_mandate"));
        buy(card, "Figma", 2_500, "Figma seat, annual").andExpect(jsonPath("$.decline_reason").value("over_transaction_limit"));
        buy(card, "Figma", 2_000, "Figma seat").andExpect(jsonPath("$.approved").value(true));
        buy(card, "Figma", 2_000, "Figma seat").andExpect(jsonPath("$.approved").value(true));
        // 4,000 spent of a 5,000 budget
        buy(card, "Figma", 1_001, "Figma seat").andExpect(jsonPath("$.decline_reason").value("outside_agent_mandate"));
    }

    @Test
    void singleUseCardsWorkOnce() throws Exception {
        String card = createAgentCard(newCompany(100_000), ", \"single_use\": true");
        verdict("consistent", "ok");

        buy(card, "Figma", 1_000, "Figma seat").andExpect(jsonPath("$.approved").value(true));
        buy(card, "Figma", 1_000, "Figma seat").andExpect(jsonPath("$.approved").value(false));
    }

    @Test
    void theCopilotBeingDownFailsClosed() throws Exception {
        String card = createAgentCard(newCompany(100_000), "");
        FakeCopilot.reply(INTENT, 502, "{\"detail\": \"LLM provider request failed\"}");

        buy(card, "Figma", 1_000, "Figma seat")
                .andExpect(jsonPath("$.approved").value(false))
                .andExpect(jsonPath("$.intent_verdict").value("unavailable"));
    }

    @Test
    void aNetworkSwipeThatSkipsTheAgentApiIsDeclined() throws Exception {
        UUID card = UUID.fromString(createAgentCard(newCompany(100_000), ""));

        var response = authorizationService.authorize(new AuthorizationRequest("net_" + UUID.randomUUID(), card,
                1_000, "USD", new AuthorizationRequest.Merchant("Figma", "5817", "US")));

        assertThat(response.declineReason()).isEqualTo(DeclineReason.OUTSIDE_AGENT_MANDATE);
    }

    @Test
    void withoutIntentCheckingTheMandateRulesAloneDecide() throws Exception {
        String card = createAgentCard(newCompany(100_000), ", \"require_intent_check\": false");
        FakeCopilot.reply(INTENT, 500, "{}"); // must not be called

        buy(card, "Figma", 1_000, "anything")
                .andExpect(jsonPath("$.approved").value(true))
                .andExpect(jsonPath("$.intent_verdict").value("not_required"));
    }

    @Test
    void listsAndRejectsOrdinaryCards() throws Exception {
        UUID company = newCompany(0);
        createAgentCard(company, "");
        mvc.perform(get("/companies/{id}/agent-cards", company)).andExpect(jsonPath("$.length()").value(1));

        UUID ordinary = newCard(company, null).id();
        buy(ordinary.toString(), "Figma", 100, "x y z")
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error.code").value("not_an_agent_card"));
        mvc.perform(get("/agent-cards/{id}", UUID.randomUUID())).andExpect(status().isNotFound());
    }

    @Test
    void validatesTheRequest() throws Exception {
        mvc.perform(post("/agent-cards").contentType(APPLICATION_JSON)
                        .content("{\"company_id\": \"" + newCompany(0) + "\", \"agent_name\": \"x\", \"purpose\": \"\"}"))
                .andExpect(status().isBadRequest());
    }
}
