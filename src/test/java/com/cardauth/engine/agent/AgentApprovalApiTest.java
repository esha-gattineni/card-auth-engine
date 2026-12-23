package com.cardauth.engine.agent;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.http.MediaType.APPLICATION_JSON;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.cardauth.engine.authorization.AuthorizationRequest;
import com.cardauth.engine.authorization.AuthorizationService;
import com.cardauth.engine.authorization.DeclineReason;
import com.cardauth.engine.support.PostgresTestBase;
import com.jayway.jsonpath.JsonPath;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

/** Agent cards with a person in the loop, and the runaway-agent limit. No AI needed. */
class AgentApprovalApiTest extends PostgresTestBase {

    @Autowired
    MockMvc mvc;

    @Autowired
    AuthorizationService authorizations;

    String agentCard(UUID company, String extra) throws Exception {
        String json = mvc.perform(post("/agent-cards").contentType(APPLICATION_JSON).content("""
                        {"company_id": "%s", "agent_name": "Travel bot", "purpose": "Book team travel",
                         "budget_minor": 100000, "require_intent_check": false %s}
                        """.formatted(company, extra)))
                .andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString();
        return JsonPath.read(json, "$.card.id");
    }

    ResultActions buy(String cardId, long cents) throws Exception {
        return mvc.perform(post("/agent-cards/{id}/purchases", cardId).contentType(APPLICATION_JSON).content("""
                {"merchant": {"name": "Delta", "mcc": "4511", "country": "US"},
                 "amount_minor": %d, "description": "Flight to the offsite"}
                """.formatted(cents)));
    }

    @Test
    void purchasesOverTheThresholdWaitForAPersonThenGoThroughEveryRule() throws Exception {
        UUID company = newCompany(500_000);
        String card = agentCard(company, ", \"approval_above_minor\": 20000");

        buy(card, 15_000).andExpect(jsonPath("$.status").value("approved"));

        String pending = buy(card, 45_000)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("pending_approval"))
                .andExpect(jsonPath("$.approved").value(false))
                .andReturn().getResponse().getContentAsString();
        String approvalId = JsonPath.read(pending, "$.approval_id");

        mvc.perform(get("/companies/{id}/agent-approvals", company).param("status", "pending"))
                .andExpect(jsonPath("$.length()").value(1))
                .andExpect(jsonPath("$[0].amount_minor").value(45000))
                .andExpect(jsonPath("$[0].agent_name").value("Travel bot"));

        String approved = mvc.perform(post("/agent-approvals/{id}/approve", approvalId)
                        .contentType(APPLICATION_JSON).content("{\"by\": \"Esha\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("approved"))
                .andReturn().getResponse().getContentAsString();
        String authId = JsonPath.read(approved, "$.authorization_id");

        mvc.perform(get("/authorizations/{id}", authId))
                .andExpect(jsonPath("$.rules_evaluated[?(@.rule == 'agent_human_approval')].detail")
                        .value(org.hamcrest.Matchers.hasItem(org.hamcrest.Matchers.startsWith("Approved by Esha"))));
        mvc.perform(get("/agent-approvals/{id}", approvalId))
                .andExpect(jsonPath("$.status").value("approved"))
                .andExpect(jsonPath("$.decided_by").value("Esha"))
                .andExpect(jsonPath("$.authorization_id").value(authId));

        // Approving twice doesn't charge twice
        mvc.perform(post("/agent-approvals/{id}/approve", approvalId)).andExpect(status().isConflict());
        mvc.perform(get("/agent-cards/{id}", card))
                .andExpect(jsonPath("$.spent_minor").value(60000))
                .andExpect(jsonPath("$.remaining_budget_minor").value(40000));
    }

    @Test
    void aDeclinedApprovalNeverSwipes() throws Exception {
        UUID company = newCompany(500_000);
        String card = agentCard(company, ", \"approval_above_minor\": 1000");
        String approvalId = JsonPath.read(buy(card, 5_000).andReturn().getResponse().getContentAsString(),
                "$.approval_id");

        mvc.perform(post("/agent-approvals/{id}/decline", approvalId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("declined"));
        mvc.perform(post("/agent-approvals/{id}/approve", approvalId)).andExpect(status().isConflict());
        mvc.perform(get("/agent-cards/{id}", card)).andExpect(jsonPath("$.spent_minor").value(0));
    }

    @Test
    void aNetworkSwipeCantSkipTheApproval() throws Exception {
        String card = agentCard(newCompany(500_000), ", \"approval_above_minor\": 1000");

        DeclineReason reason = authorizations.authorize(new AuthorizationRequest("net_" + UUID.randomUUID(),
                UUID.fromString(card), 5_000, "USD", new AuthorizationRequest.Merchant("Delta", "4511", "US")))
                .declineReason();

        assertThat(reason).isEqualTo(DeclineReason.OUTSIDE_AGENT_MANDATE);
    }

    @Test
    void aRunawayAgentIsStoppedByItsHourlyLimit() throws Exception {
        String card = agentCard(newCompany(500_000), ", \"max_purchases_per_hour\": 2");

        mvc.perform(get("/agent-cards/{id}", card))
                .andExpect(jsonPath("$.card.controls.velocity[0].window_minutes").value(60))
                .andExpect(jsonPath("$.card.controls.velocity[0].max_count").value(2))
                .andExpect(jsonPath("$.mandate.max_purchases_per_hour").value(2));
        buy(card, 1_000).andExpect(jsonPath("$.approved").value(true));
        buy(card, 1_000).andExpect(jsonPath("$.approved").value(true));
        buy(card, 1_000)
                .andExpect(jsonPath("$.approved").value(false))
                .andExpect(jsonPath("$.decline_reason").value("velocity_limit"));
    }

    @Test
    void agentCardsGetAnHourlyLimitByDefault() throws Exception {
        String card = agentCard(newCompany(500_000), "");
        mvc.perform(get("/agent-cards/{id}", card))
                .andExpect(jsonPath("$.mandate.max_purchases_per_hour").value(20));
    }
}
