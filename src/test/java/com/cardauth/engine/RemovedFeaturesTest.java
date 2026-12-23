package com.cardauth.engine;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.http.MediaType.APPLICATION_JSON;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.cardauth.engine.card.Card;
import com.cardauth.engine.support.PostgresTestBase;
import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.web.servlet.MockMvc;
import org.testcontainers.containers.PostgreSQLContainer;

/** Agent cards, the AI copilot and backtesting are really gone, and left nothing unsafe behind. */
class RemovedFeaturesTest extends PostgresTestBase {

    @Autowired
    MockMvc mvc;

    @Test
    void theirEndpointsNoLongerExist() throws Exception {
        UUID company = newCompany(10_000);
        Card card = newCard(company, null);

        mvc.perform(get("/copilot")).andExpect(status().isNotFound());
        mvc.perform(get("/companies/{id}/agent-cards", company)).andExpect(status().isNotFound());
        mvc.perform(post("/agent-cards").contentType(APPLICATION_JSON).content("{}")).andExpect(status().isNotFound());
        mvc.perform(post("/cards/{id}/backtest", card.id()).contentType(APPLICATION_JSON).content("{}"))
                .andExpect(status().isNotFound());
        // A deleted route and a missing card look alike, so show the card itself is still there
        mvc.perform(get("/cards/{id}", card.id())).andExpect(status().isOk()).andExpect(jsonPath("$.status").value("active"));
    }

    /** Without the agent rules, a live agent card would become a normal card with almost no limits. */
    @Test
    void upgradingFreezesAgentCardsAndLeavesNormalCardsAlone() {
        try (PostgreSQLContainer<?> old = new PostgreSQLContainer<>("postgres:16-alpine")) {
            old.start();
            var source = new DriverManagerDataSource(old.getJdbcUrl(), old.getUsername(), old.getPassword());
            JdbcTemplate db = new JdbcTemplate(source);
            Flyway.configure().dataSource(source).target("9").load().migrate();
            UUID company = db.queryForObject("INSERT INTO companies (name) VALUES ('Old Co') RETURNING id", UUID.class);
            UUID agent = card(db, company, "Agent: bot");
            UUID person = card(db, company, "Maya");
            db.update("INSERT INTO agent_mandates (card_id, agent_name, purpose, mandate_hash) VALUES (?, 'bot', 'buy fonts', ?)",
                    agent, "a".repeat(64));

            Flyway.configure().dataSource(source).load().migrate();

            assertThat(statusOf(db, agent)).isEqualTo("frozen");
            assertThat(statusOf(db, person)).isEqualTo("active");
        }
    }

    private static UUID card(JdbcTemplate db, UUID company, String holder) {
        return db.queryForObject("INSERT INTO cards (company_id, cardholder_name, last4) VALUES (?, ?, '1234') RETURNING id",
                UUID.class, company, holder);
    }

    private static String statusOf(JdbcTemplate db, UUID card) {
        return db.queryForObject("SELECT status::text FROM cards WHERE id = ?", String.class, card);
    }
}
