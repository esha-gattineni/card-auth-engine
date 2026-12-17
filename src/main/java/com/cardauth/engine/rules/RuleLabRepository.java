package com.cardauth.engine.rules;

import com.cardauth.engine.authorization.DeclineReason;
import com.cardauth.engine.rules.Backtester.PastSwipe;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** Reads for shadow reports and backtests. Nothing here takes a lock. */
@Repository
public class RuleLabRepository {

    private final JdbcClient jdbc;

    public RuleLabRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * The card's swipes decided by our engine since {@code seedFrom}, oldest first. Those before
     * {@code replayFrom} only seed the totals. Capped at {@code limit} rows, newest kept.
     */
    public List<PastSwipe> history(UUID cardId, Instant seedFrom, Instant replayFrom, int limit) {
        return jdbc.sql("""
                        SELECT * FROM (
                            SELECT id, created_at, amount_minor, currency, mcc, merchant_name, approved, decline_reason
                              FROM authorizations
                             WHERE card_id = :cardId AND decided_by = 'issuer' AND created_at >= :seedFrom
                             ORDER BY created_at DESC
                             LIMIT :limit) recent
                         ORDER BY created_at
                        """)
                .param("cardId", cardId)
                .param("seedFrom", OffsetDateTime.ofInstant(seedFrom, java.time.ZoneOffset.UTC))
                .param("limit", limit)
                .query((rs, row) -> {
                    Instant at = rs.getObject("created_at", OffsetDateTime.class).toInstant();
                    return new PastSwipe(
                            rs.getObject("id", UUID.class),
                            at,
                            rs.getLong("amount_minor"),
                            rs.getString("currency"),
                            rs.getString("mcc"),
                            rs.getString("merchant_name"),
                            rs.getBoolean("approved"),
                            DeclineReason.fromDb(rs.getString("decline_reason")),
                            !at.isBefore(replayFrom));
                })
                .list();
    }

    public record ShadowRow(UUID authorizationId, OffsetDateTime at, String merchantName, String mcc,
                            long amountMinor, boolean approved, DeclineReason declineReason,
                            boolean shadowApproved, DeclineReason shadowDeclineReason) {
    }

    /** Every swipe the given shadow version was checked against, newest first. */
    public List<ShadowRow> shadowResults(UUID cardId, int shadowVersion, int limit) {
        return jdbc.sql("""
                        SELECT id, created_at, merchant_name, mcc, amount_minor, approved, decline_reason,
                               shadow_approved, shadow_decline_reason
                          FROM authorizations
                         WHERE card_id = :cardId AND shadow_version = :version
                         ORDER BY created_at DESC
                         LIMIT :limit
                        """)
                .param("cardId", cardId)
                .param("version", shadowVersion)
                .param("limit", limit)
                .query((rs, row) -> new ShadowRow(
                        rs.getObject("id", UUID.class),
                        rs.getObject("created_at", OffsetDateTime.class),
                        rs.getString("merchant_name"),
                        rs.getString("mcc"),
                        rs.getLong("amount_minor"),
                        rs.getBoolean("approved"),
                        DeclineReason.fromDb(rs.getString("decline_reason")),
                        rs.getBoolean("shadow_approved"),
                        DeclineReason.fromDb(rs.getString("shadow_decline_reason"))))
                .list();
    }
}
