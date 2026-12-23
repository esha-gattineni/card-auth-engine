package com.cardauth.engine.reconciliation;

/**
 * One clearing record from the network: "charge this much for that authorization".
 *
 * @param clearingId    the network's id for this charge (our captures store it as network_capture_id)
 * @param networkAuthId the authorization it belongs to
 */
record Presentment(String clearingId, String networkAuthId, long amountMinor) {
}
