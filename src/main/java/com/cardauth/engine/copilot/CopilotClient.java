package com.cardauth.engine.copilot;

import com.cardauth.engine.card.CardControls;
import com.cardauth.engine.config.AppProperties;
import com.cardauth.engine.error.ApiException;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.time.Duration;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

/**
 * Talks to the LLM orchestration router (a separate Python service). The router picks the
 * cheapest model that can do each task and validates the model's JSON; this client turns
 * its answers into the engine's own types, which validate again.
 *
 * <p>Nothing the copilot returns is applied on its own: drafts are shown to a person, and an
 * agent's purchase still goes through every deterministic rule.
 */
@Component
public class CopilotClient {

    private static final Logger log = LoggerFactory.getLogger(CopilotClient.class);

    private final AppProperties.Copilot config;
    private final ObjectMapper json;
    private final HttpClient http;

    public CopilotClient(AppProperties properties, ObjectMapper json) {
        this.config = properties.copilot();
        this.json = json;
        // HTTP/1.1: the default h2c upgrade attempt on a POST confuses some Python servers.
        this.http = HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofSeconds(3))
                .build();
    }

    // ---- what the router returns (snake_case, unknown fields ignored) ----------------------

    /** Which model answered, why it was picked, and what it cost. */
    public record Routing(String modelSelected, double complexityScore, String reason) {
    }

    public record Usage(Double costUsd, double latencyMs) {
    }

    public record RuleDraft(CardControls controls, String summary, List<String> unsupported,
                            List<String> assumptions, String modelUsed, boolean fallbackUsed,
                            Routing routing, Usage usage) {
    }

    public record Explanation(String headline, String explanation, List<String> nextSteps,
                              String modelUsed, Routing routing, Usage usage) {
    }

    public record IntentVerdict(String verdict, String reason, String modelUsed, Routing routing, Usage usage) {

        public boolean consistent() {
            return "consistent".equals(verdict);
        }
    }

    // ---- what we send -------------------------------------------------------------------------

    public record RuleParseRequest(String text, String currency, CardControls currentControls,
                                   String cardholderName) {
    }

    public record RuleCheckView(String rule, boolean passed, String detail) {
    }

    public record ExplainRequest(boolean approved, String declineReason, long amountMinor, String currency,
                                 String merchantName, String mcc, String cardholderName,
                                 List<RuleCheckView> rulesEvaluated, String decidedBy, String audience) {
    }

    public record Mandate(String purpose, String agentName, Long maxAmountMinor,
                          List<String> allowedMerchants, List<String> allowedMccs) {
    }

    public record Purchase(String merchantName, String mcc, long amountMinor, String currency,
                           String description) {
    }

    public record IntentRequest(Mandate mandate, Purchase purchase, long latencyBudgetMs) {
    }

    // ---- calls -------------------------------------------------------------------------------

    public boolean enabled() {
        return config != null && config.enabled();
    }

    public RuleDraft parseRules(RuleParseRequest request) {
        return post("/api/v1/cards/rules/parse", request, RuleDraft.class, config.timeoutMs());
    }

    public Explanation explain(ExplainRequest request) {
        return post("/api/v1/cards/decisions/explain", request, Explanation.class, config.timeoutMs());
    }

    public IntentVerdict checkIntent(Mandate mandate, Purchase purchase) {
        // Leave the router a little headroom inside our own timeout to answer with an error.
        long budget = Math.max(500, config.intentTimeoutMs() - 500);
        return post("/api/v1/cards/agent-purchases/check-intent",
                new IntentRequest(mandate, purchase, budget), IntentVerdict.class, config.intentTimeoutMs());
    }

    private <T> T post(String path, Object body, Class<T> type, long timeoutMs) {
        if (!enabled()) {
            throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "copilot_disabled",
                    "The AI copilot is not configured (set COPILOT_URL)");
        }
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(config.baseUrl().replaceAll("/+$", "") + path))
                .timeout(Duration.ofMillis(timeoutMs))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(write(body)));
        if (config.apiKey() != null && !config.apiKey().isBlank()) {
            request.header("Authorization", "Bearer " + config.apiKey());
        }
        HttpResponse<String> response;
        try {
            response = http.send(request.build(), HttpResponse.BodyHandlers.ofString());
        } catch (HttpTimeoutException e) {
            throw new ApiException(HttpStatus.GATEWAY_TIMEOUT, "copilot_timeout", "The AI copilot took too long to answer");
        } catch (IOException e) {
            log.warn("Copilot unreachable: {}", e.toString());
            throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "copilot_unavailable", "The AI copilot is unreachable");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "copilot_unavailable", "Interrupted");
        }
        if (response.statusCode() == 503) {
            throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "copilot_unavailable",
                    "The AI copilot has no model available: " + detail(response.body()));
        }
        if (response.statusCode() / 100 != 2) {
            throw new ApiException(HttpStatus.BAD_GATEWAY, "copilot_failed",
                    "The AI copilot could not answer (" + response.statusCode() + "): " + detail(response.body()));
        }
        try {
            return json.readValue(response.body(), type);
        } catch (IOException e) {
            // Includes a CardControls the engine rejects (for example a negative limit)
            String message = e.getCause() instanceof IllegalArgumentException iae ? iae.getMessage() : "unreadable answer";
            throw new ApiException(HttpStatus.BAD_GATEWAY, "copilot_failed", "The AI copilot returned " + message);
        }
    }

    private String detail(String body) {
        try {
            JsonNode node = json.readTree(body);
            return node.path("detail").isTextual() ? node.path("detail").asText() : "error";
        } catch (IOException e) {
            return "error";
        }
    }

    private String write(Object body) {
        try {
            return json.writeValueAsString(body);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }
}
