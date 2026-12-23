package com.cardauth.engine.risk;

import com.cardauth.engine.security.CompanyOwned;
import java.time.OffsetDateTime;
import java.util.UUID;

/** Something the risk rules noticed, and what the engine did about it. */
public record RiskAlert(UUID id, String kind, UUID cardId, String cardLast4, String cardholderName,
                        UUID companyId, String merchantName, String detail, String action,
                        OffsetDateTime createdAt, String networkAuthId) implements CompanyOwned {

    public static final String CARD = "card_testing_card";
    public static final String MERCHANT = "card_testing_merchant";
    public static final String REUSED_ID = "payment_id_reused";

    RiskAlert withoutCard() {
        return new RiskAlert(id, kind, null, null, null, companyId, merchantName, detail, action, createdAt,
                networkAuthId);
    }
}
