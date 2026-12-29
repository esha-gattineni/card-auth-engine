package com.cardauth.engine.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.http.MediaType.APPLICATION_JSON;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.cardauth.engine.support.PostgresTestBase;
import java.util.Collections;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

/** Password guessing slows down, and huge request bodies are refused. */
class LimitsTest extends PostgresTestBase {

    private static final String PASSWORD = "correct horse battery";

    @Autowired
    MockMvc mvc;

    @Autowired
    AccountService accounts;

    @Autowired
    JdbcTemplate jdbc;

    // ---- sign-in ------------------------------------------------------------

    @Test
    void fiveWrongPasswordsBlockEvenTheRightOne() throws Exception {
        String email = newUser();
        String home = newAddress();
        for (int i = 0; i < LoginLimiter.PER_ACCOUNT_AND_ADDRESS; i++) {
            assertThat(login(email, "wrong password!", home)).isEqualTo(401);
        }
        mvc.perform(loginRequest(email.toUpperCase(), PASSWORD, home)).andExpect(status().isTooManyRequests())
                .andExpect(jsonPath("$.error.code").value("too_many_logins"));
        assertThat(login(email, PASSWORD, newAddress())).isEqualTo(200); // the real owner, somewhere else
    }

    @Test
    void theBlockEndsByItselfAndRetryingDoesNotExtendIt() throws Exception {
        String email = newUser();
        String home = newAddress();
        for (int i = 0; i < LoginLimiter.PER_ACCOUNT_AND_ADDRESS + 3; i++) {
            login(email, "wrong password!", home);
        }
        assertThat(jdbc.queryForObject("SELECT count(*) FROM login_attempts WHERE address = ?", Integer.class, home))
                .isEqualTo(LoginLimiter.PER_ACCOUNT_AND_ADDRESS);
        jdbc.update("UPDATE login_attempts SET at = at - interval '15 minutes' WHERE address = ?", home);
        assertThat(login(email, PASSWORD, home)).isEqualTo(200);
    }

    @Test
    void signingInClearsEarlierTypos() throws Exception {
        String email = newUser();
        String home = newAddress();
        for (int round = 0; round < 3; round++) {
            for (int i = 0; i < LoginLimiter.PER_ACCOUNT_AND_ADDRESS - 1; i++) {
                assertThat(login(email, "wrong password!", home)).isEqualTo(401);
            }
            assertThat(login(email, PASSWORD, home)).isEqualTo(200);
        }
    }

    @Test
    void oneAddressCantTryManyAccounts() throws Exception {
        String attacker = newAddress();
        for (int i = 0; i < LoginLimiter.PER_ADDRESS; i++) {
            assertThat(login("someone" + i + "@test.local", "wrong password!", attacker)).isEqualTo(401);
        }
        assertThat(login("one-more@test.local", "wrong password!", attacker)).isEqualTo(429);
    }

    @Test
    void manyAddressesCantTryOneAccount() throws Exception {
        String email = newUser();
        for (int i = 0; i < LoginLimiter.PER_ACCOUNT; i++) {
            assertThat(login(email, "wrong password!", newAddress())).isEqualTo(401);
        }
        assertThat(login(email, "wrong password!", newAddress())).isEqualTo(429);
    }

    @Test
    void guessesSentAtTheSameInstantDontSlipThrough() throws Exception {
        String email = newUser();
        String attacker = newAddress();
        try (var pool = Executors.newFixedThreadPool(16)) {
            Callable<Integer> guess = () -> login(email, "wrong password!", attacker);
            var answers = pool.invokeAll(Collections.nCopies(40, guess));
            int checked = 0;
            for (Future<Integer> answer : answers) {
                checked += answer.get() == 401 ? 1 : 0;
            }
            assertThat(checked).isLessThanOrEqualTo(LoginLimiter.PER_ACCOUNT_AND_ADDRESS);
        }
    }

    @Test
    void ipv6NeighboursCountAsOneAddress() {
        assertThat(LoginLimiter.network("2001:db8:1:2::1")).isEqualTo(LoginLimiter.network("2001:db8:1:2:ffff::9"))
                .isNotEqualTo(LoginLimiter.network("2001:db8:1:3::1"));
        assertThat(LoginLimiter.network("203.0.113.7")).isEqualTo("203.0.113.7");
    }

    // ---- request bodies -----------------------------------------------------

    @Test
    void aClearingFileCanBeTwoMegabytesAndNoMore() throws Exception {
        int limit = 2 * 1024 * 1024;
        mvc.perform(file(limit)).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error.code").value("invalid_clearing_file")); // read, and it's nonsense
        mvc.perform(file(limit + 1)).andExpect(status().isPayloadTooLarge())
                .andExpect(jsonPath("$.error.code").value("too_large"))
                .andExpect(jsonPath("$.error.message").value("This is too large. The limit is 2 MB"));
    }

    @Test
    void otherBodiesCanBe64Kilobytes() throws Exception {
        String name = "{\"name\": \"" + "x".repeat(64 * 1024) + "\"}";
        mvc.perform(post("/companies").contentType(APPLICATION_JSON).content(name))
                .andExpect(status().isPayloadTooLarge());
        mvc.perform(post("/auth/login").contentType(APPLICATION_JSON).content(name))
                .andExpect(status().isPayloadTooLarge());
    }

    // ---- helpers ------------------------------------------------------------

    private static MockHttpServletRequestBuilder file(int bytes) {
        return post("/reconciliation/files").contentType("text/csv").content("x".repeat(bytes));
    }

    private int login(String email, String password, String address) throws Exception {
        return mvc.perform(loginRequest(email, password, address)).andReturn().getResponse().getStatus();
    }

    private static MockHttpServletRequestBuilder loginRequest(String email, String password, String address) {
        return post("/auth/login").contentType(APPLICATION_JSON).with(r -> {
            r.setRemoteAddr(address);
            return r;
        }).content("{\"email\": \"" + email + "\", \"password\": \"" + password + "\"}");
    }

    private String newUser() {
        String email = UUID.randomUUID() + "@test.local";
        accounts.createUser(email, "Test Person", PASSWORD, null);
        return email;
    }

    /** Any text works as an address, so tests never share one. */
    private static String newAddress() {
        return "test-" + UUID.randomUUID();
    }
}
