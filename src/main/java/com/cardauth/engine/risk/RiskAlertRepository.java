package com.cardauth.engine.risk;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
public class RiskAlertRepository {

    private static final String SELECT = """
            SELECT r.id, r.kind, r.card_id, c.last4, c.cardholder_name, r.company_id, r.merchant_name,
                   r.detail, r.action, r.created_at, r.network_auth_id
              FROM risk_alerts r
              LEFT JOIN cards c ON c.id = r.card_id
            """;

    private final JdbcClient jdbc;

    public RiskAlertRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public UUID insert(String kind, UUID cardId, UUID companyId, String merchantName, String detail, String action) {
        return jdbc.sql("""
                        INSERT INTO risk_alerts (kind, card_id, company_id, merchant_name, detail, action)
                        VALUES (:kind, :cardId, :companyId, :merchant, :detail, :action)
                        RETURNING id
                        """)
                .param("kind", kind)
                .param("cardId", cardId)
                .param("companyId", companyId)
                .param("merchant", merchantName)
                .param("detail", detail)
                .param("action", action)
                .query((rs, row) -> rs.getObject("id", UUID.class))
                .single();
    }

    /** Alerts the card's company that a payment id was reused. Empty if this exact mismatch was already reported. */
    public Optional<UUID> insertReusedId(String networkAuthId, UUID cardId, String merchantName, String detail,
                                         String action) {
        return jdbc.sql("""
                        INSERT INTO risk_alerts (kind, network_auth_id, card_id, company_id, merchant_name, detail, action)
                        SELECT :kind, :networkAuthId, c.id, c.company_id, :merchant, :detail, :action
                          FROM cards c
                         WHERE c.id = :cardId
                        ON CONFLICT DO NOTHING
                        RETURNING id
                        """)
                .param("kind", RiskAlert.REUSED_ID)
                .param("networkAuthId", networkAuthId)
                .param("cardId", cardId)
                .param("merchant", merchantName)
                .param("detail", detail)
                .param("action", action)
                .query((rs, row) -> rs.getObject("id", UUID.class))
                .optional();
    }

    /** True if this merchant already has a card-testing alert in the window, so we raise one per burst. */
    public boolean merchantAlertedSince(String merchantName, int windowMinutes) {
        return jdbc.sql("""
                        SELECT EXISTS (SELECT 1 FROM risk_alerts
                                        WHERE kind = 'card_testing_merchant' AND merchant_name = :merchant
                                          AND created_at > now() - make_interval(mins => :window))
                        """)
                .param("merchant", merchantName)
                .param("window", windowMinutes)
                .query(Boolean.class)
                .single();
    }

    public Optional<RiskAlert> find(UUID id) {
        return jdbc.sql(SELECT + " WHERE r.id = :id").param("id", id).query((rs, row) -> map(rs)).optional();
    }

    public List<RiskAlert> recent(UUID companyId, int limit) {
        String where = companyId == null ? "" : " WHERE r.company_id = :companyId OR r.company_id IS NULL";
        JdbcClient.StatementSpec spec = jdbc.sql(SELECT + where + " ORDER BY r.created_at DESC LIMIT :limit")
                .param("limit", limit);
        if (companyId != null) {
            spec = spec.param("companyId", companyId);
        }
        return spec.query((rs, row) -> map(rs)).list();
    }

    private static RiskAlert map(java.sql.ResultSet rs) throws java.sql.SQLException {
        return new RiskAlert(
                rs.getObject("id", UUID.class),
                rs.getString("kind"),
                rs.getObject("card_id", UUID.class),
                rs.getString("last4"),
                rs.getString("cardholder_name"),
                rs.getObject("company_id", UUID.class),
                rs.getString("merchant_name"),
                rs.getString("detail"),
                rs.getString("action"),
                rs.getObject("created_at", OffsetDateTime.class),
                rs.getString("network_auth_id"));
    }
}
