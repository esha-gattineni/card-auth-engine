package com.cardauth.engine.payments;

import java.time.OffsetDateTime;
import java.util.UUID;

/** A supplier a company pays by bank transfer. Only the last 4 digits of the account are kept. */
public record Payee(UUID id, UUID companyId, String name, String routingNumber, String accountLast4,
                    OffsetDateTime createdAt) {
}
