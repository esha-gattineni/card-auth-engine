package com.cardauth.engine.card;

import java.time.OffsetDateTime;

/** A draft of a card's rules running in shadow: checked on every swipe, deciding nothing. */
public record ShadowRules(CardControls controls, int version, OffsetDateTime startedAt) {
}
