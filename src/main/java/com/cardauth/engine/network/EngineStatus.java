package com.cardauth.engine.network;

import java.time.OffsetDateTime;
import java.util.Set;

/**
 * Is our engine answering, and if not, what is the network doing meanwhile.
 *
 * @param queuedAdvices        decisions the network made that we haven't caught up on yet
 * @param standInLimitMinor    the network approves up to this amount while we're down
 * @param standInBlockedMccs   ... except these merchant categories
 * @param lastReconciliation   the report from the most recent catch-up, if any
 */
public record EngineStatus(
        boolean online,
        OffsetDateTime offlineSince,
        int queuedAdvices,
        long standInLimitMinor,
        Set<String> standInBlockedMccs,
        Reconciliation lastReconciliation) {

    /** For one company's users: the report lists other companies' payments. */
    EngineStatus withoutReport() {
        return new EngineStatus(online, offlineSince, queuedAdvices, standInLimitMinor, standInBlockedMccs, null);
    }
}
