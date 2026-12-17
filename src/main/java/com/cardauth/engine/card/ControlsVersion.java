package com.cardauth.engine.card;

import java.time.OffsetDateTime;

/** One numbered version of a card's rules. {@code kind} is "live" or "shadow". */
public record ControlsVersion(int version, String kind, CardControls controls, String note,
                              OffsetDateTime createdAt) {
}
