package com.cardauth.engine.disputes;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
class DisputeRepository {

    private static final String SELECT = """
            SELECT d.*, a.merchant_name, c.last4, c.cardholder_name
              FROM disputes d
              JOIN authorizations a ON a.id = d.authorization_id
              JOIN cards c ON c.id = a.card_id
            """;

    /** A charge with money left that can still be disputed. */
    public record DisputableCharge(UUID authorizationId, String merchantName, String mcc, String cardLast4,
                                   String cardholderName, long chargedMinor, long disputableMinor,
                                   OffsetDateTime createdAt) {
    }

    private final JdbcClient jdbc;

    DisputeRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    UUID insert(UUID authorizationId, UUID companyId, long amountMinor, String reason, String note, int responseDays) {
        return jdbc.sql("""
                        INSERT INTO disputes (authorization_id, company_id, amount_minor, reason, note, respond_by)
                        VALUES (:authorizationId, :companyId, :amount, :reason, :note, now() + make_interval(days => :days))
                        RETURNING id
                        """)
                .param("authorizationId", authorizationId)
                .param("companyId", companyId)
                .param("amount", amountMinor)
                .param("reason", reason)
                .param("note", note)
                .param("days", responseDays)
                .query((rs, row) -> rs.getObject("id", UUID.class))
                .single();
    }

    Optional<Dispute> find(UUID id) {
        return jdbc.sql(SELECT + " WHERE d.id = :id").param("id", id).query((rs, row) -> map(rs)).optional();
    }

    Optional<Dispute> lock(UUID id) {
        return jdbc.sql(SELECT + " WHERE d.id = :id FOR UPDATE OF d")
                .param("id", id).query((rs, row) -> map(rs)).optional();
    }

    List<Dispute> forCompany(UUID companyId, int limit) {
        return jdbc.sql(SELECT + """
                         WHERE d.company_id = :companyId
                         ORDER BY (d.resolved_at IS NULL) DESC, d.created_at DESC
                         LIMIT :limit
                        """)
                .param("companyId", companyId)
                .param("limit", limit)
                .query((rs, row) -> map(rs))
                .list();
    }

    List<DisputableCharge> disputable(UUID companyId, int maxAgeDays, int limit) {
        return jdbc.sql("""
                        SELECT * FROM (
                          SELECT a.id, a.merchant_name, a.mcc, c.last4, c.cardholder_name, a.captured_minor, a.created_at,
                                 a.captured_minor - a.refunded_minor - COALESCE((
                                   SELECT sum(d.amount_minor) FROM disputes d
                                    WHERE d.authorization_id = a.id), 0) AS disputable
                            FROM authorizations a
                            JOIN cards c ON c.id = a.card_id
                           WHERE c.company_id = :companyId
                             AND a.captured_minor > 0
                             AND a.created_at > now() - make_interval(days => :days)) x
                         WHERE disputable > 0
                         ORDER BY created_at DESC
                         LIMIT :limit
                        """)
                .param("companyId", companyId)
                .param("days", maxAgeDays)
                .param("limit", limit)
                .query((rs, row) -> new DisputableCharge(
                        rs.getObject("id", UUID.class),
                        rs.getString("merchant_name"),
                        rs.getString("mcc"),
                        rs.getString("last4"),
                        rs.getString("cardholder_name"),
                        rs.getLong("captured_minor"),
                        rs.getLong("disputable"),
                        rs.getObject("created_at", OffsetDateTime.class)))
                .list();
    }

    /** Everything ever disputed on this charge, including lost disputes: each part can be disputed once. */
    long disputedEver(UUID authorizationId) {
        return jdbc.sql("SELECT COALESCE(sum(amount_minor), 0) FROM disputes WHERE authorization_id = :id")
                .param("id", authorizationId)
                .query(Long.class)
                .single();
    }

    boolean olderThan(UUID authorizationId, int days) {
        return jdbc.sql("SELECT created_at <= now() - make_interval(days => :days) FROM authorizations WHERE id = :id")
                .param("days", days)
                .param("id", authorizationId)
                .query(Boolean.class)
                .single();
    }

    void saveEvidence(UUID id, String evidence) {
        jdbc.sql("UPDATE disputes SET status = 'under_review', merchant_evidence = :evidence WHERE id = :id")
                .param("evidence", evidence).param("id", id).update();
    }

    void resolve(UUID id, String status, String resolution, long unrecoveredMinor) {
        jdbc.sql("""
                        UPDATE disputes
                           SET status = :status, resolution = :resolution,
                               unrecovered_minor = :unrecovered, resolved_at = now()
                         WHERE id = :id
                        """)
                .param("status", status)
                .param("resolution", resolution)
                .param("unrecovered", unrecoveredMinor)
                .param("id", id)
                .update();
    }

    List<UUID> pastDeadline(int limit) {
        return jdbc.sql("""
                        SELECT id FROM disputes
                         WHERE status = 'waiting_for_merchant' AND respond_by <= now()
                         ORDER BY respond_by
                         LIMIT :limit
                        """)
                .param("limit", limit)
                .query((rs, row) -> rs.getObject("id", UUID.class))
                .list();
    }

    private static Dispute map(ResultSet rs) throws SQLException {
        return new Dispute(
                rs.getObject("id", UUID.class),
                rs.getObject("authorization_id", UUID.class),
                rs.getObject("company_id", UUID.class),
                rs.getString("merchant_name"),
                rs.getString("last4"),
                rs.getString("cardholder_name"),
                rs.getLong("amount_minor"),
                rs.getString("reason"),
                rs.getString("note"),
                rs.getString("status"),
                rs.getString("merchant_evidence"),
                rs.getObject("respond_by", OffsetDateTime.class),
                rs.getString("resolution"),
                rs.getLong("unrecovered_minor"),
                rs.getObject("resolved_at", OffsetDateTime.class),
                rs.getObject("created_at", OffsetDateTime.class));
    }
}
