package com.cardauth.engine.network;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.File;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/**
 * A real crash: starts the real server as its own process, approves payments during an outage,
 * kills the process (like kill -9, no clean shutdown), starts it again and counts.
 * Talks only over HTTP and SQL, so it can run against any version of the code.
 */
@Testcontainers
class CrashRecoveryTest {

    private static final String LEO = "d0000000-0000-0000-0000-000000000002"; // demo card, $10,000 company
    private static final int PAYMENTS = 20;

    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine");

    @TempDir
    Path logs;

    private final HttpClient http = HttpClient.newHttpClient();
    private Process server;
    private int port;
    private String token = "";

    @AfterEach
    void stop() {
        if (server != null) {
            server.destroyForcibly();
        }
    }

    @Test
    void everyPaymentApprovedDuringAnOutageSurvivesAKilledServer() throws Exception {
        startServer();
        send("PUT", "/engine/status", "{\"online\": false}");
        for (int i = 0; i < PAYMENTS; i++) {
            assertThat(send("POST", "/terminal/payments", """
                    {"card_id": "%s", "amount_minor": 5000, "merchant": {"name": "Cafe", "mcc": "5812"}}
                    """.formatted(LEO))).contains("\"approved\":true").contains("network_stand_in");
        }

        server.destroyForcibly().waitFor();
        startServer();

        JdbcTemplate db = new JdbcTemplate(new DriverManagerDataSource(
                POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword()));
        // Recovery runs just after startup, so give it a moment
        long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
        while (recorded(db) < PAYMENTS && System.nanoTime() < deadline) {
            Thread.sleep(100);
        }
        assertThat(recorded(db)).as("payments in our books after the restart").isEqualTo(PAYMENTS);
        assertThat(db.queryForObject("SELECT sum(held_minor) FROM authorizations WHERE card_id = ?::uuid", Long.class, LEO))
                .isEqualTo(PAYMENTS * 5_000L);
        assertThat(send("GET", "/ledger/health", null)).contains("\"healthy\":true");
    }

    private static int recorded(JdbcTemplate db) {
        return db.queryForObject("SELECT count(*) FROM authorizations WHERE card_id = ?::uuid", Integer.class, LEO);
    }

    private void startServer() throws Exception {
        try (ServerSocket free = new ServerSocket(0)) {
            port = free.getLocalPort();
        }
        File log = logs.resolve("server.log").toFile();
        ProcessBuilder builder = new ProcessBuilder(List.of(
                Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-cp", System.getProperty("java.class.path"), "com.cardauth.engine.CardAuthApplication"));
        builder.environment().putAll(java.util.Map.of("DB_URL", POSTGRES.getJdbcUrl(),
                "DB_USER", POSTGRES.getUsername(), "DB_PASSWORD", POSTGRES.getPassword(),
                "PORT", String.valueOf(port), "DEMO_SEED", "true", "SIMULATOR_AUTO_START", "false", "DEMO_MODE", "true"));
        server = builder.redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.appendTo(log)).start();
        for (int i = 0; i < 600 && server.isAlive(); i++) {
            try {
                if (send("GET", "/actuator/health", null).contains("UP") && signIn()) {
                    return;
                }
            } catch (java.io.IOException notUpYet) {
                // keep waiting
            }
            Thread.sleep(100);
        }
        throw new AssertionError("Server didn't start:\n" + java.nio.file.Files.readString(log.toPath()));
    }

    /** Versions from before logins have no such page, and need no token. False if the demo users aren't there yet. */
    private boolean signIn() throws Exception {
        String answer = send("POST", "/auth/demo-login", "{\"email\": \"admin@demo.local\"}");
        Matcher found = Pattern.compile("\"token\":\"([^\"]+)\"").matcher(answer);
        token = found.find() ? found.group(1) : "";
        return !token.isEmpty() || !answer.contains("demo_user_not_found");
    }

    private String send(String method, String path, String body) throws Exception {
        HttpRequest request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
                .timeout(Duration.ofSeconds(10))
                .header("Content-Type", "application/json")
                .header("Authorization", "Bearer " + token)
                .method(method, body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body))
                .build();
        return http.send(request, HttpResponse.BodyHandlers.ofString()).body();
    }
}
