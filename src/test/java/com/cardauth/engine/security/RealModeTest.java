package com.cardauth.engine.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.http.MediaType.APPLICATION_JSON;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/** With demo mode off, which is the default: no visitors, no simulator, a real first admin. */
@SpringBootTest(properties = {"app.admin.email=boss@bank.test", "app.admin.password=a long first password"})
@AutoConfigureMockMvc
@Testcontainers
class RealModeTest {

    @Container
    @ServiceConnection
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine");

    @Autowired
    MockMvc mvc;

    @Autowired
    AccountService accounts;

    @Autowired
    FirstUsers firstUsers;

    @Autowired
    JdbcTemplate jdbc;

    @Test
    void demoDoorsAreShutEvenForTheAdmin() throws Exception {
        String admin = "Bearer " + accounts.login("boss@bank.test", "a long first password").token();
        mvc.perform(get("/auth/demo-users")).andExpect(content().json("[]", org.springframework.test.json.JsonCompareMode.STRICT));
        mvc.perform(post("/auth/demo-login").contentType(APPLICATION_JSON).content("{\"email\": \"admin@demo.local\"}"))
                .andExpect(status().isUnauthorized());
        mvc.perform(post("/simulator/stress").header("Authorization", admin)).andExpect(status().isForbidden());
        mvc.perform(get("/terminal/cards").header("Authorization", admin)).andExpect(status().isForbidden());
        mvc.perform(put("/engine/status").header("Authorization", admin).contentType(APPLICATION_JSON)
                .content("{\"online\": false}")).andExpect(status().isForbidden());
        mvc.perform(get("/companies").header("Authorization", admin)).andExpect(status().isOk());
        assertThat(jdbc.queryForObject("SELECT count(*) FROM companies", Integer.class)).isZero(); // no demo data
    }

    @Test
    void theAdminCanAddUsers() throws Exception {
        String admin = "Bearer " + accounts.login("boss@bank.test", "a long first password").token();
        String user = "{\"email\": \"new@bank.test\", \"name\": \"New\", \"password\": \"another long one\"}";
        mvc.perform(post("/users").header("Authorization", admin).contentType(APPLICATION_JSON).content(user))
                .andExpect(status().isCreated());
        mvc.perform(post("/users").header("Authorization", admin).contentType(APPLICATION_JSON).content(user))
                .andExpect(status().isConflict());
        mvc.perform(post("/users").header("Authorization", admin).contentType(APPLICATION_JSON)
                .content(user.replace("another long one", "short"))).andExpect(status().isBadRequest());
        // 40 characters, but 80 bytes
        mvc.perform(post("/users").header("Authorization", admin).contentType(APPLICATION_JSON)
                .content(user.replace("another long one", "é".repeat(40)))).andExpect(status().isBadRequest());
    }

    @Test
    void visitorsFromAnEarlierDemoAreSignedOut() throws Exception {
        jdbc.update("INSERT INTO app_users (email, name, role) VALUES ('admin@demo.local', 'Bank admin', 'issuer_admin')");
        String visitor = "Bearer " + accounts.loginWithoutPassword("admin@demo.local").token();
        firstUsers.run(null);
        mvc.perform(get("/companies").header("Authorization", visitor)).andExpect(status().isUnauthorized());
    }

    @Test
    void withNoKeySetNobodyIsTheNetwork() throws Exception {
        mvc.perform(post("/network/authorizations").header("Authorization", "Bearer ")
                .contentType(APPLICATION_JSON).content("{}")).andExpect(status().isUnauthorized());
    }
}
