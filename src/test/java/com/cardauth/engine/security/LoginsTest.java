package com.cardauth.engine.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.http.MediaType.APPLICATION_JSON;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.cardauth.engine.authorization.AuthorizationService;
import com.cardauth.engine.support.PostgresTestBase;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.http.HttpMethod;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;

/** Who can sign in, what each role may do, and that companies never see each other. */
class LoginsTest extends PostgresTestBase {

    private static final String PASSWORD = "correct horse battery";

    /** The only addresses that work without signing in. */
    private static final Set<String> PUBLIC = Set.of("/auth/login", "/auth/demo-users", "/auth/demo-login");

    @Autowired
    MockMvc mvc;

    @Autowired
    AccountService accounts;

    @Autowired
    AuthorizationService authorizations;

    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    @Qualifier("requestMappingHandlerMapping")
    RequestMappingHandlerMapping mappings;

    UUID mine;
    UUID theirs;
    UUID theirCard;
    UUID theirPayment;
    String finance; // signed in as my company's finance admin

    @BeforeEach
    void twoCompanies() {
        mine = newCompany(10_000);
        theirs = newCompany(10_000);
        theirCard = newCard(theirs, null).id();
        theirPayment = authorizations.authorize(swipe(theirCard, 1_000, "5812")).authorizationId();
        finance = "Bearer " + accounts.login(newUser(mine), PASSWORD).token();
    }

    // ---- signing in ---------------------------------------------------------

    @Test
    void signInUseTheTokenAndSignOut() throws Exception {
        String email = newUser(mine);
        String answer = mvc.perform(post("/auth/login").contentType(APPLICATION_JSON).content(login(email, PASSWORD)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.role").value("finance_admin"))
                .andExpect(jsonPath("$.company_id").value(mine.toString()))
                .andReturn().getResponse().getContentAsString();
        String token = "Bearer " + answer.replaceAll(".*\"token\":\"([^\"]+)\".*", "$1");

        mvc.perform(get("/companies").header("Authorization", token)).andExpect(status().isOk());
        mvc.perform(post("/auth/logout").header("Authorization", token)).andExpect(status().isNoContent());
        mvc.perform(get("/companies").header("Authorization", token)).andExpect(status().isUnauthorized());
    }

    @Test
    void aWrongPasswordAndAnUnknownEmailLookTheSame() throws Exception {
        for (String body : List.of(login(newUser(mine), "wrong password!"), login("nobody@test.local", PASSWORD))) {
            mvc.perform(post("/auth/login").contentType(APPLICATION_JSON).content(body))
                    .andExpect(status().isUnauthorized())
                    .andExpect(jsonPath("$.error.message").value("Wrong email or password"));
        }
    }

    @Test
    void anExpiredTokenStopsWorking() throws Exception {
        jdbc.update("UPDATE app_sessions SET expires_at = now() - interval '1 second' WHERE token_hash = ?",
                AccountService.sha256(finance.substring(7)));
        mvc.perform(get("/companies").header("Authorization", finance)).andExpect(status().isUnauthorized());
    }

    @Test
    void neitherPasswordsNorTokensAreStored() {
        assertThat(jdbc.queryForObject("SELECT count(*) FROM app_users WHERE password_hash LIKE ?", Integer.class,
                "%" + PASSWORD + "%")).isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM app_sessions WHERE token_hash = ?", Integer.class,
                finance.substring(7))).isZero();
    }

    @Test
    void theDemoLoginNeverOpensAnAccountThatHasAPassword() throws Exception {
        mvc.perform(post("/auth/demo-login").contentType(APPLICATION_JSON)
                .content("{\"email\": \"" + newUser(null) + "\"}")).andExpect(status().isNotFound());
    }

    // ---- roles ----------------------------------------------------------------

    /** Goes through every endpoint the app has, so a new one can't be left open by accident. */
    @Test
    void everythingElseNeedsASignIn() throws Exception {
        List<String> open = new ArrayList<>();
        for (Endpoint e : endpoints()) {
            int status = mvc.perform(e.request().header("Authorization", "none")).andReturn().getResponse().getStatus();
            if (status != 401 && !PUBLIC.contains(e.path())) {
                open.add(e + " answered " + status);
            }
        }
        assertThat(open).isEmpty();
    }

    @Test
    void theNetworksKeyOnlyOpensTheNetworksEndpoints() throws Exception {
        for (Endpoint e : endpoints()) {
            if (!e.path().startsWith("/network/") && !PUBLIC.contains(e.path())) {
                mvc.perform(e.request().header("Authorization", "Bearer " + NETWORK_KEY)).andExpect(status().isForbidden());
            }
        }
        mvc.perform(post("/network/authorizations").contentType(APPLICATION_JSON).content("{}")
                .header("Authorization", finance)).andExpect(status().isForbidden());
    }

    @ParameterizedTest
    @ValueSource(strings = {"/reconciliation/runs", "/ledger/accounts", "/ledger/health", "/simulator/auto",
        "/simulator/clearing-file", "/actuator/metrics"})
    void aCompanyCantSeeWhatCoversEveryCompany(String path) throws Exception {
        mvc.perform(get(path).header("Authorization", finance)).andExpect(status().isForbidden());
    }

    @Test
    void aCompanyCantResolveDiscrepanciesOrStopTheEngine() throws Exception {
        mvc.perform(post("/reconciliation/discrepancies/{id}/resolve", UUID.randomUUID()).header("Authorization", finance)
                .contentType(APPLICATION_JSON).content("{\"note\": \"ok\"}")).andExpect(status().isForbidden());
        mvc.perform(put("/engine/status").header("Authorization", finance)
                .contentType(APPLICATION_JSON).content("{\"online\": false}")).andExpect(status().isForbidden());
    }

    // ---- companies are kept apart -----------------------------------------------

    /** Every endpoint about one company, card or payment, called with another company's id. */
    @Test
    void anotherCompanysThingsLookLikeTheyDontExist() throws Exception {
        List<String> leaks = new ArrayList<>();
        int checked = 0;
        for (Endpoint e : endpoints()) {
            UUID id = e.path().startsWith("/companies/") ? theirs : e.path().startsWith("/cards/") ? theirCard
                    : e.path().startsWith("/authorizations/") ? theirPayment : null;
            if (id != null) {
                checked++;
                int status = mvc.perform(e.request(id).header("Authorization", finance)).andReturn().getResponse().getStatus();
                if (status != 404) {
                    leaks.add(e + " answered " + status);
                }
            }
        }
        assertThat(leaks).isEmpty();
        assertThat(checked).isGreaterThan(10);
    }

    @Test
    void listsOnlyShowTheCallersOwnCompany() throws Exception {
        mvc.perform(get("/companies").header("Authorization", finance))
                .andExpect(jsonPath("$.length()").value(1)).andExpect(jsonPath("$[0].id").value(mine.toString()));
        // Asking for the other company by name doesn't help
        mvc.perform(get("/authorizations").param("company_id", theirs.toString()).header("Authorization", finance))
                .andExpect(jsonPath("$.length()").value(0));
        mvc.perform(get("/authorizations").param("card_id", theirCard.toString()).header("Authorization", finance))
                .andExpect(jsonPath("$.length()").value(0));
        mvc.perform(get("/terminal/cards").header("Authorization", finance))
                .andExpect(jsonPath("$.length()").value(0));
    }

    @Test
    void idsInTheBodyAreCheckedToo() throws Exception {
        mvc.perform(post("/cards").header("Authorization", finance).contentType(APPLICATION_JSON)
                        .content("{\"company_id\": \"" + theirs + "\", \"cardholder_name\": \"Eve\"}"))
                .andExpect(status().isNotFound());
        mvc.perform(post("/terminal/payments").header("Authorization", finance).contentType(APPLICATION_JSON)
                        .content("{\"card_id\": \"" + theirCard
                                + "\", \"amount_minor\": 100, \"merchant\": {\"name\": \"Shop\", \"mcc\": \"5812\"}}"))
                .andExpect(status().isNotFound());
        for (String path : List.of("/simulator/swipes", "/simulator/double-swipes")) {
            mvc.perform(post(path).header("Authorization", finance).contentType(APPLICATION_JSON)
                    .content("{\"card_id\": \"" + theirCard + "\"}")).andExpect(status().isNotFound());
        }
    }

    // ---- helpers ------------------------------------------------------------------

    private record Endpoint(RequestMethod method, String path) {

        MockHttpServletRequestBuilder request(UUID id) {
            Object[] variables = path.chars().filter(c -> c == '{').mapToObj(i -> (Object) "1").toArray();
            if (variables.length > 0) {
                variables[0] = id;
            }
            return MockMvcRequestBuilders
                    .request(HttpMethod.valueOf(method.name()), path, variables)
                    .contentType(APPLICATION_JSON).content("{}");
        }

        MockHttpServletRequestBuilder request() {
            return request(UUID.randomUUID());
        }
    }

    /** Every address in our own controllers. */
    private List<Endpoint> endpoints() {
        List<Endpoint> all = new ArrayList<>();
        mappings.getHandlerMethods().forEach((info, handler) -> {
            if (handler.getBeanType().getName().startsWith("com.cardauth")) {
                info.getMethodsCondition().getMethods().forEach(method ->
                        info.getPatternValues().forEach(path -> all.add(new Endpoint(method, path))));
            }
        });
        assertThat(all).hasSizeGreaterThan(35);
        return all;
    }

    private String newUser(UUID company) {
        String email = UUID.randomUUID() + "@test.local";
        accounts.createUser(email, "Test Person", PASSWORD, company);
        return email;
    }

    private static String login(String email, String password) {
        return "{\"email\": \"" + email + "\", \"password\": \"" + password + "\"}";
    }
}
