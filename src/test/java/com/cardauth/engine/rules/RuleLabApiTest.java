package com.cardauth.engine.rules;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.http.MediaType.APPLICATION_JSON;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.cardauth.engine.authorization.AuthorizationResponse;
import com.cardauth.engine.authorization.AuthorizationService;
import com.cardauth.engine.authorization.DeclineReason;
import com.cardauth.engine.card.Card;
import com.cardauth.engine.card.CardControls;
import com.cardauth.engine.support.PostgresTestBase;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.web.servlet.MockMvc;

class RuleLabApiTest extends PostgresTestBase {

    @Autowired
    AuthorizationService authorizations;

    @Autowired
    MockMvc mvc;

    @Autowired
    JdbcClient jdbc;

    Integer stampedVersion(AuthorizationResponse r) {
        return jdbc.sql("SELECT controls_version FROM authorizations WHERE id = :id")
                .param("id", r.authorizationId()).query(Integer.class).single();
    }

    @Test
    void everyRulesChangeIsAVersionAndEverySwipeIsStampedWithOne() throws Exception {
        Card card = newCard(newCompany(100_000), new CardControls(10_000L, null, null, null)); // v2
        AuthorizationResponse first = authorizations.authorize(swipe(card.id(), 1_000, "5812"));
        cardService.setControls(card.id(), new CardControls(500L, null, null, null)); // v3
        AuthorizationResponse second = authorizations.authorize(swipe(card.id(), 1_000, "5812"));

        assertThat(stampedVersion(first)).isEqualTo(2);
        assertThat(stampedVersion(second)).isEqualTo(3);
        assertThat(second.declineReason()).isEqualTo(DeclineReason.OVER_TRANSACTION_LIMIT);

        mvc.perform(get("/cards/{id}/controls/versions", card.id()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(3))
                .andExpect(jsonPath("$[0].version").value(3))
                .andExpect(jsonPath("$[2].note").value("Card issued"));

        mvc.perform(post("/cards/{id}/controls/versions/2/rollback", card.id()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.controls_version").value(4))
                .andExpect(jsonPath("$.controls.per_txn_limit_minor").value(10000));
        assertThat(authorizations.authorize(swipe(card.id(), 1_000, "5812")).approved()).isTrue();
    }

    @Test
    void versionHistoryCantBeRewritten() {
        Card card = newCard(newCompany(1_000), null);
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> jdbc.sql(
                        "UPDATE card_control_versions SET note = 'x' WHERE card_id = :id")
                .param("id", card.id()).update()).isInstanceOf(Exception.class);
    }

    @Test
    void shadowRulesRecordWhatTheyWouldHaveDoneWithoutDecidingAnything() throws Exception {
        Card card = newCard(newCompany(100_000), null);

        mvc.perform(put("/cards/{id}/shadow-controls", card.id()).contentType(APPLICATION_JSON)
                        .content("{\"per_txn_limit_minor\": 2000, \"blocked_mccs\": [\"5813\"]}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.shadow.version").value(2))
                .andExpect(jsonPath("$.shadow.controls.per_txn_limit_minor").value(2000));

        AuthorizationResponse big = authorizations.authorize(swipe(card.id(), 5_000, "5812"));
        AuthorizationResponse bar = authorizations.authorize(swipe(card.id(), 1_000, "5813"));
        AuthorizationResponse small = authorizations.authorize(swipe(card.id(), 1_000, "5812"));

        // Live rules decided: everything approved
        assertThat(big.approved()).isTrue();
        assertThat(bar.approved()).isTrue();
        assertThat(small.approved()).isTrue();

        mvc.perform(get("/cards/{id}/shadow-report", card.id()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.version").value(2))
                .andExpect(jsonPath("$.swipes").value(3))
                .andExpect(jsonPath("$.agreed").value(1))
                .andExpect(jsonPath("$.would_decline").value(2))
                .andExpect(jsonPath("$.would_decline_minor").value(6000))
                .andExpect(jsonPath("$.draft_declines_by_reason.over_transaction_limit").value(1))
                .andExpect(jsonPath("$.draft_declines_by_reason.merchant_category_blocked").value(1));

        // The receipt shows both answers
        mvc.perform(get("/authorizations/{id}", big.authorizationId()))
                .andExpect(jsonPath("$.approved").value(true))
                .andExpect(jsonPath("$.shadow_approved").value(false))
                .andExpect(jsonPath("$.shadow_decline_reason").value("over_transaction_limit"));

        mvc.perform(post("/cards/{id}/shadow-controls/promote", card.id()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.controls_version").value(3))
                .andExpect(jsonPath("$.shadow").doesNotExist());
        assertThat(authorizations.authorize(swipe(card.id(), 5_000, "5812")).declineReason())
                .isEqualTo(DeclineReason.OVER_TRANSACTION_LIMIT);
    }

    @Test
    void stoppingShadowModeLeavesLiveRulesAlone() throws Exception {
        Card card = newCard(newCompany(100_000), new CardControls(9_000L, null, null, null));
        mvc.perform(put("/cards/{id}/shadow-controls", card.id()).contentType(APPLICATION_JSON)
                .content("{\"per_txn_limit_minor\": 100}")).andExpect(status().isOk());

        mvc.perform(delete("/cards/{id}/shadow-controls", card.id()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.controls.per_txn_limit_minor").value(9000))
                .andExpect(jsonPath("$.shadow").doesNotExist());
        mvc.perform(get("/cards/{id}/shadow-report", card.id())).andExpect(status().isNotFound());
        mvc.perform(post("/cards/{id}/shadow-controls/promote", card.id())).andExpect(status().isConflict());
    }

    @Test
    void backtestReplaysHistoryAgainstADraftWithoutChangingAnything() throws Exception {
        Card card = newCard(newCompany(1_000_000), null);
        for (long cents : new long[] {4_000, 4_000, 4_000, 30_000}) {
            authorizations.authorize(swipe(card.id(), cents, "5812"));
        }
        authorizations.authorize(swipe(card.id(), 2_000, "5813"));

        mvc.perform(post("/cards/{id}/backtest", card.id()).contentType(APPLICATION_JSON).content("""
                        {"days": 7, "controls": {"monthly_limit_minor": 10000, "blocked_mccs": ["5813"]}}
                        """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.swipes").value(5))
                .andExpect(jsonPath("$.current.approved").value(5))
                .andExpect(jsonPath("$.draft.approved").value(2))
                .andExpect(jsonPath("$.newly_declined").value(3))
                .andExpect(jsonPath("$.newly_declined_minor").value(36000))
                .andExpect(jsonPath("$.draft_declines_by_reason.over_monthly_limit").value(2))
                .andExpect(jsonPath("$.draft_declines_by_reason.merchant_category_blocked").value(1))
                .andExpect(jsonPath("$.changes.length()").value(3))
                .andExpect(jsonPath("$.assumptions.length()").value(3));

        // Nothing changed on the card
        assertThat(cardService.get(card.id()).controlsVersion()).isEqualTo(1);
        mvc.perform(post("/cards/{id}/backtest", card.id()).contentType(APPLICATION_JSON)
                .content("{\"days\": 400, \"controls\": {}}")).andExpect(status().isBadRequest());
    }
}
