package com.cardauth.engine.support;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

import com.cardauth.engine.authorization.AuthorizationRequest;
import com.cardauth.engine.card.Card;
import com.cardauth.engine.card.CardControls;
import com.cardauth.engine.card.CardService;
import com.cardauth.engine.company.CompanyService;
import com.cardauth.engine.security.AccountService;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterAll;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.autoconfigure.web.servlet.MockMvcBuilderCustomizer;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.testcontainers.containers.PostgreSQLContainer;

/**
 * Base class for tests that need the real database.
 *
 * <p>One Postgres container is started for the whole test run and shared by
 * every test class (the "singleton container" pattern), so tests stay fast.
 * Flyway runs the real migrations against it on startup. Each test creates its
 * own companies and cards, so tests don't depend on each other.
 */
@SpringBootTest(properties = {
    "app.demo.enabled=true",
    "app.demo.seed-on-startup=true",
    "app.network-api-key=" + PostgresTestBase.NETWORK_KEY})
@Import(PostgresTestBase.SignedIn.class)
@AutoConfigureMockMvc
public abstract class PostgresTestBase {

    protected static final String NETWORK_KEY = "test-network-key";

    /**
     * Requests are signed in unless a test says otherwise: as the card network on /network,
     * and as the bank's admin everywhere else. A test that sets its own Authorization header keeps it.
     */
    @TestConfiguration
    static class SignedIn {

        @Bean
        MockMvcBuilderCustomizer signIn(ObjectProvider<AccountService> accounts) {
            AtomicReference<String> admin = new AtomicReference<>();
            return builder -> builder.defaultRequest(get("/").with(request -> {
                if (request.getHeader("Authorization") == null) {
                    if (request.getRequestURI().startsWith("/network/")) {
                        request.addHeader("Authorization", "Bearer " + NETWORK_KEY);
                    } else {
                        admin.compareAndSet(null, accounts.getObject().loginWithoutPassword("admin@demo.local").token());
                        request.addHeader("Authorization", "Bearer " + admin.get());
                    }
                }
                return request;
            }));
        }
    }

    @ServiceConnection
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine");

    static {
        POSTGRES.start();
    }

    /** Demo mode refuses to start on a database with real accounts, and later test classes start on this one. */
    @AfterAll
    static void removeRealAccounts(@Autowired JdbcTemplate jdbc) {
        jdbc.update("UPDATE app_users SET password_hash = NULL WHERE password_hash IS NOT NULL");
    }

    @Autowired
    protected CompanyService companyService;

    @Autowired
    protected CardService cardService;

    /** A new company with {@code cents} available. */
    protected UUID newCompany(long cents) {
        UUID id = companyService.create("Test Co " + UUID.randomUUID().toString().substring(0, 6)).id();
        if (cents > 0) {
            companyService.fund(id, cents);
        }
        return id;
    }

    protected Card newCard(UUID companyId, CardControls controls) {
        Card card = cardService.create(companyId, "Test Holder", null);
        return controls == null ? card : cardService.setControls(card.id(), controls);
    }

    /**
     * A swipe at its own merchant name, so the card-testing detector (which watches tiny swipes
     * from many cards at one merchant) never links unrelated tests.
     */
    protected static AuthorizationRequest swipe(UUID cardId, long cents, String mcc) {
        String id = UUID.randomUUID().toString();
        return new AuthorizationRequest("net_" + id, cardId, cents, "USD",
                new AuthorizationRequest.Merchant("Test Merchant " + id.substring(0, 8), mcc, "US"));
    }

    protected static AuthorizationRequest swipeAt(UUID cardId, long cents, String mcc, String merchant) {
        return new AuthorizationRequest("net_" + UUID.randomUUID(), cardId, cents, "USD",
                new AuthorizationRequest.Merchant(merchant, mcc, "US"));
    }
}
