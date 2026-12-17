package com.cardauth.engine.card;

/**
 * At most {@code maxCount} approved swipes, and at most {@code maxAmountMinor} cents, in any
 * rolling window of {@code windowMinutes}. Either limit can be left out, not both.
 *
 * <p>Examples: 5 swipes in 10 minutes (card testing and runaway agents), $1,000 a day.
 */
public record VelocityLimit(int windowMinutes, Integer maxCount, Long maxAmountMinor) {

    /** 30 days: longer than that is what the monthly limit is for. */
    public static final int MAX_WINDOW_MINUTES = 30 * 24 * 60;

    public VelocityLimit {
        if (windowMinutes < 1 || windowMinutes > MAX_WINDOW_MINUTES) {
            throw new IllegalArgumentException("velocity window_minutes must be between 1 and " + MAX_WINDOW_MINUTES);
        }
        if (maxCount == null && maxAmountMinor == null) {
            throw new IllegalArgumentException("a velocity limit needs max_count, max_amount_minor or both");
        }
        if (maxCount != null && maxCount < 1) {
            throw new IllegalArgumentException("velocity max_count must be positive");
        }
        if (maxAmountMinor != null && maxAmountMinor < 1) {
            throw new IllegalArgumentException("velocity max_amount_minor must be positive");
        }
    }

    /** "10 minutes", "1 hour", "1 day": for receipts. */
    public String windowLabel() {
        if (windowMinutes % 1440 == 0) {
            int days = windowMinutes / 1440;
            return days == 1 ? "1 day" : days + " days";
        }
        if (windowMinutes % 60 == 0) {
            int hours = windowMinutes / 60;
            return hours == 1 ? "1 hour" : hours + " hours";
        }
        return windowMinutes == 1 ? "1 minute" : windowMinutes + " minutes";
    }
}
