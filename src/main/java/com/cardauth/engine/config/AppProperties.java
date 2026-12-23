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
        Copilot copilot,
        Risk risk,
        Banking banking) {

    /**
     * Bank payments and disputes.
     *
     * @param approvalAboveMinor  payments to one payee adding up to more than this in 24 hours need a second person
     * @param settleSeconds       how long the simulated bank takes (a real one takes a business day or so)
     * @param disputeResponseDays how long the merchant has to answer a dispute before it loses by default
     */
    public record Banking(long approvalAboveMinor, int settleSeconds, int disputeResponseDays) {
    }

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

    /**
     * Card-testing detection. Only swipes at or under {@code smallAmountMinor} are looked at.
     * A card is suspected after {@code cardAttempts} tiny swipes, or tiny swipes at
     * {@code cardMerchants} different merchants, within {@code windowMinutes}. A merchant is
     * suspected when tiny swipes from {@code merchantCards} different cards arrive in the window.
     */
    public record Risk(boolean cardTestingEnabled, long smallAmountMinor, int windowMinutes,
                       int cardAttempts, int cardMerchants, int merchantCards) {

        public Risk {
            if (smallAmountMinor < 1 || smallAmountMinor > 500) {
                // 500 matches the partial index authorizations_small_by_merchant_idx
                throw new IllegalArgumentException("app.risk.small-amount-minor must be between 1 and 500");
            }
            if (windowMinutes < 1 || cardAttempts < 2 || cardMerchants < 2 || merchantCards < 2) {
                throw new IllegalArgumentException("app.risk thresholds are too low");
            }
        }
    }

    public boolean supportsCurrency(String currency) {
        return supportedCurrencies.contains(currency);
    }
}
