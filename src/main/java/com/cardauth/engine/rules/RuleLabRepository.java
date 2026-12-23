package com.cardauth.engine.rules;

import com.cardauth.engine.authorization.DeclineReason;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** Reads for shadow reports. Nothing here takes a lock. */
@Repository
public class RuleLabRepository {

    private final JdbcClient jdbc;

    public RuleLabRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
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
