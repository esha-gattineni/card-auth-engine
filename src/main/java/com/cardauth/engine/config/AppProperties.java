package com.cardauth.engine.config;

import java.util.List;
import org.springframework.boot.context.properties.ConfigurationProperties;

/** Business rules and feature switches, from the {@code app:} section of application.yml. */
@ConfigurationProperties("app")
public record AppProperties(
        int holdExpiryDays,
        int overcapturePercent,
        List<String> supportedCurrencies,
        Demo demo,
        Simulator simulator,
        Cors cors,
        Copilot copilot) {

    /** Load the demo companies and cards when the database is empty. */
    public record Demo(boolean seedOnStartup) {
    }

    /** The fake card network. {@code autoStart} sends a swipe every {@code intervalMs}. */
    public record Simulator(boolean autoStart, long intervalMs, int maxStressCount) {
    }

    /** Websites allowed to call the API from a browser (the dashboard). */
    public record Cors(List<String> allowedOrigins) {
    }

    /**
     * The AI copilot: the LLM orchestration router that turns plain-English rules into controls,
     * explains decisions and checks AI agents' purchases. Off when {@code baseUrl} is blank.
     */
    public record Copilot(String baseUrl, String apiKey, long timeoutMs, long intentTimeoutMs) {

        public boolean enabled() {
            return baseUrl != null && !baseUrl.isBlank();
        }
    }

    public boolean supportsCurrency(String currency) {
        return supportedCurrencies.contains(currency);
    }
}
