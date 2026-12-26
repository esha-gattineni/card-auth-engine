package com.cardauth.engine.reconciliation;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

/**
 * The AI investigator's answer about one discrepancy. Advice only: a person still decides.
 *
 * @param status         running, done or failed
 * @param recommendation correct_books, ask_network, note_only or person_must_look
 */
public record Investigation(
        UUID id,
        UUID discrepancyId,
        String status,
        String askedBy,
        String cause,
        String summary,
        List<Evidence> evidence,
        String recommendation,
        String model,
        OffsetDateTime createdAt) {

    /** A record the answer is based on, and what it shows. */
    public record Evidence(String id, String says) {
    }
}
