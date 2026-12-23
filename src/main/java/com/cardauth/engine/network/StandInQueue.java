package com.cardauth.engine.network;

import com.cardauth.engine.authorization.AuthorizationRequest;
import com.cardauth.engine.authorization.StandInAdvice;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/**
 * The network's decisions waiting for our engine, in the database so they survive a crash.
 * A decision is saved before the merchant hears it, and only leaves "pending" after the
 * engine has recorded it.
 */
@Repository
class StandInQueue {

    record CardInfo(UUID id, String last4, String cardholderName, UUID companyId) {
    }

    record Queued(StandInAdvice advice, CardInfo card, OffsetDateTime decidedAt) {

        String networkAuthId() {
            return advice.request().networkAuthId();
        }
    }

    private static final String SELECT = """
            SELECT q.network_auth_id, q.card_id, q.amount_minor, q.currency, q.merchant_name, q.mcc,
                   q.merchant_country, q.approved, q.reason, q.decided_at,
                   c.last4, c.cardholder_name, c.company_id
              FROM stand_in_advices q JOIN cards c ON c.id = q.card_id
            """;

    private final JdbcClient jdbc;

    StandInQueue(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /** False if this payment id already has a decision. */
    boolean add(StandInAdvice advice) {
        AuthorizationRequest r = advice.request();
        return jdbc.sql("""
                        INSERT INTO stand_in_advices (network_auth_id, card_id, amount_minor, currency,
                                                      merchant_name, mcc, merchant_country, approved, reason)
                        VALUES (:id, :card, :amount, :currency, :merchant, :mcc, :country, :approved, :reason)
                        ON CONFLICT (network_auth_id) DO NOTHING
                        """)
                .param("id", r.networkAuthId()).param("card", r.cardId())
                .param("amount", r.amountMinor()).param("currency", r.currency())
                .param("merchant", r.merchant().name()).param("mcc", r.merchant().mcc())
                .param("country", r.merchant().country())
                .param("approved", advice.approved()).param("reason", advice.standInReason())
                .update() == 1;
    }

    Optional<Queued> find(String networkAuthId) {
        return jdbc.sql(SELECT + " WHERE q.network_auth_id = :id").param("id", networkAuthId)
                .query((rs, row) -> map(rs)).optional();
    }

    /** Oldest first. */
    List<Queued> pending() {
        return jdbc.sql(SELECT + " WHERE q.status = 'pending' ORDER BY q.decided_at, q.network_auth_id")
                .query((rs, row) -> map(rs)).list();
    }

    int size() {
        return jdbc.sql("SELECT count(*) FROM stand_in_advices WHERE status = 'pending'").query(Integer.class).single();
    }

    boolean cardExists(UUID cardId) {
        return jdbc.sql("SELECT EXISTS (SELECT 1 FROM cards WHERE id = :id)").param("id", cardId)
                .query(Boolean.class).single();
    }

    /** False if someone else settled it first (two servers catching up at once), so it's counted once. */
    boolean markRecorded(String networkAuthId) {
        return settle(networkAuthId, "recorded", null);
    }

    boolean markFailed(String networkAuthId, String error) {
        return settle(networkAuthId, "failed", error);
    }

    private boolean settle(String networkAuthId, String status, String error) {
        return jdbc.sql("""
                        UPDATE stand_in_advices
                           SET status = :status, settled_at = now(), attempts = attempts + 1, last_error = :error
                         WHERE network_auth_id = :id AND status = 'pending'
                        """)
                .param("status", status).param("error", error).param("id", networkAuthId).update() == 1;
    }

    /** Stays pending: the next catch-up tries again. */
    void markForRetry(String networkAuthId, String error) {
        jdbc.sql("""
                        UPDATE stand_in_advices SET attempts = attempts + 1, last_error = :error
                         WHERE network_auth_id = :id AND status = 'pending'
                        """).param("error", error).param("id", networkAuthId).update();
    }

    private static Queued map(ResultSet rs) throws SQLException {
        UUID cardId = rs.getObject("card_id", UUID.class);
        AuthorizationRequest request = new AuthorizationRequest(rs.getString("network_auth_id"), cardId,
                rs.getLong("amount_minor"), rs.getString("currency"),
                new AuthorizationRequest.Merchant(rs.getString("merchant_name"), rs.getString("mcc"),
                        rs.getString("merchant_country")));
        return new Queued(new StandInAdvice(request, rs.getBoolean("approved"), rs.getString("reason")),
                new CardInfo(cardId, rs.getString("last4"), rs.getString("cardholder_name"),
                        rs.getObject("company_id", UUID.class)),
                rs.getObject("decided_at", OffsetDateTime.class));
    }
}
