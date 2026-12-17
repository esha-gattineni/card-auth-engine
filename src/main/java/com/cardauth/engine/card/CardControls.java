package com.cardauth.engine.card;

import java.util.List;
import java.util.regex.Pattern;

/**
 * Spending rules for one card. {@code null} means "no rule of this type".
 *
 * @param perTxnLimitMinor  max for a single purchase, in cents
 * @param monthlyLimitMinor max per calendar month (UTC), in cents
 * @param allowedMccs       if set, ONLY these merchant categories are allowed
 * @param blockedMccs       these merchant categories are always declined
 * @param velocity          rolling-window limits on approved swipes (count and/or amount)
 */
public record CardControls(
        Long perTxnLimitMinor,
        Long monthlyLimitMinor,
        List<String> allowedMccs,
        List<String> blockedMccs,
        List<VelocityLimit> velocity) {

    private static final Pattern MCC = Pattern.compile("\\d{4}");

    /** Enough for "per 10 minutes, per hour, per day, per week" with room to spare. */
    public static final int MAX_VELOCITY_LIMITS = 5;

    public static final CardControls NONE = new CardControls(null, null, null, null, null);

    public CardControls {
        requirePositive(perTxnLimitMinor, "per_txn_limit_minor");
        requirePositive(monthlyLimitMinor, "monthly_limit_minor");
        allowedMccs = cleanMccs(allowedMccs, "allowed_mccs");
        blockedMccs = cleanMccs(blockedMccs, "blocked_mccs");
        velocity = cleanVelocity(velocity);
    }

    /** The rules without velocity limits. */
    public CardControls(Long perTxnLimitMinor, Long monthlyLimitMinor, List<String> allowedMccs,
                        List<String> blockedMccs) {
        this(perTxnLimitMinor, monthlyLimitMinor, allowedMccs, blockedMccs, null);
    }

    public CardControls withVelocity(List<VelocityLimit> limits) {
        return new CardControls(perTxnLimitMinor, monthlyLimitMinor, allowedMccs, blockedMccs, limits);
    }

    /** The longest velocity window, or 0 if there are none. */
    public int longestVelocityWindowMinutes() {
        return velocity == null ? 0 : velocity.stream().mapToInt(VelocityLimit::windowMinutes).max().orElse(0);
    }

    private static List<VelocityLimit> cleanVelocity(List<VelocityLimit> limits) {
        if (limits == null || limits.isEmpty()) {
            return null;
        }
        if (limits.size() > MAX_VELOCITY_LIMITS) {
            throw new IllegalArgumentException("at most " + MAX_VELOCITY_LIMITS + " velocity limits per card");
        }
        if (limits.stream().anyMatch(java.util.Objects::isNull)) {
            throw new IllegalArgumentException("velocity limits can't be null");
        }
        return List.copyOf(limits);
    }

    private static void requirePositive(Long value, String field) {
        if (value != null && value <= 0) {
            throw new IllegalArgumentException(field + " must be positive");
        }
    }

    private static List<String> cleanMccs(List<String> mccs, String field) {
        if (mccs == null || mccs.isEmpty()) {
            return null; // an empty list means "no rule", same as null
        }
        for (String mcc : mccs) {
            if (mcc == null || !MCC.matcher(mcc).matches()) {
                throw new IllegalArgumentException(field + " must contain 4-digit merchant category codes, got: " + mcc);
            }
        }
        return List.copyOf(mccs);
    }
}
