package com.cardauth.engine.config;

import java.util.List;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.util.unit.DataSize;

/** Business rules and feature switches, from the {@code app:} section of application.yml. */
@ConfigurationProperties("app")
public record AppProperties(
        int holdExpiryDays,
        int overcapturePercent,
        int clearingDueDays,
        List<String> supportedCurrencies,
        Demo demo,
        Simulator simulator,
        Cors cors,
        Risk risk,
        String networkApiKey,
        Admin admin,
        Investigator investigator,
        Limits limits) {

    /**
     * @param enabled       demo mode: visitors sign in without a password, and the simulator, phone
     *                      terminal and outage switch work. Never with real data.
     * @param seedOnStartup load the demo companies and cards when the database is empty
     */
    public record Demo(boolean enabled, boolean seedOnStartup) {
    }

    /** The first admin account, created on startup when there are no users yet. */
    public record Admin(String email, String password) {
    }

    /**
     * The AI investigator service. Off until it has both an address and a key.
     *
     * @param key        shared with the service; it only opens the read-only /evidence addresses here
     * @param dailyLimit investigations a day for everyone together, because each one costs money
     */
    public record Investigator(String url, String key, int dailyLimit, int timeoutSeconds) {

        public boolean enabled() {
            return url != null && !url.isBlank() && key != null && !key.isBlank();
        }
    }

    /** The fake card network. {@code autoStart} sends a swipe every {@code intervalMs}. */
    public record Simulator(boolean autoStart, long intervalMs, int maxStressCount) {
    }

    /** The largest request bodies we read, so one huge upload can't use up the server's memory. */
    public record Limits(DataSize body, DataSize clearingFile) {
    }

    /** Websites allowed to call the API from a browser (the dashboard). */
    public record Cors(List<String> allowedOrigins) {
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
