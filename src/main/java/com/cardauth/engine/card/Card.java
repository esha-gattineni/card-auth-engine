package com.cardauth.engine.card;

import java.time.OffsetDateTime;
import java.util.UUID;

/**
 * A card with its rules and how much it has spent this month. What the API returns.
 *
 * @param controlsVersion the version number of {@code controls}
 * @param shadow          a draft running in shadow, or null
 */
public record Card(
        UUID id,
        UUID companyId,
        String cardholderName,
        String last4,
        CardStatus status,
        CardControls controls,
        int controlsVersion,
        ShadowRules shadow,
        long spentThisMonthMinor,
        OffsetDateTime createdAt) {
}
