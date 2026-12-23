package com.cardauth.engine.events;

import com.cardauth.engine.authorization.AuthStatus;
import com.cardauth.engine.authorization.DeclineReason;
import com.cardauth.engine.security.CompanyOwned;
import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.UUID;

/**
 * Sent to the dashboard for every swipe decision and every change to a swipe afterwards.
 *
 * @param kind         authorization, duplicate, capture, reversal, refund, expiry,
 *                     stand_in (the network decided while we were down) or advice (we caught up on it)
 * @param decidedBy    "issuer" or "network_stand_in"
 */
public record SwipeEvent(
        String kind,
        UUID authorizationId,
        String networkId,
        UUID cardId,
        String cardLast4,
        String cardholderName,
        UUID companyId,
        String merchantName,
        String mcc,
        long amountMinor,
        String currency,
        Boolean approved,
        DeclineReason declineReason,
        AuthStatus status,
        BigDecimal decisionMs,
        Long availableAfterMinor,
        OffsetDateTime at,
        String decidedBy,
        Boolean engineWouldApprove,
        DeclineReason engineDeclineReason,
        Long uncoveredMinor) implements CompanyOwned {

    /** For events where the stand-in fields don't apply. */
    public SwipeEvent(String kind, UUID authorizationId, String networkId, UUID cardId, String cardLast4,
                      String cardholderName, UUID companyId, String merchantName, String mcc, long amountMinor,
                      String currency, Boolean approved, DeclineReason declineReason, AuthStatus status,
                      BigDecimal decisionMs, Long availableAfterMinor, OffsetDateTime at) {
        this(kind, authorizationId, networkId, cardId, cardLast4, cardholderName, companyId, merchantName, mcc,
                amountMinor, currency, approved, declineReason, status, decisionMs, availableAfterMinor, at,
                null, null, null, null);
    }
}
