package com.cardauth.engine.agent;

import com.cardauth.engine.authorization.AuthorizationRules.AgentMandate;
import java.sql.Array;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
public class AgentMandateRepository {

    /** A mandate row as stored, with the fields the API shows. */
    public record StoredMandate(UUID cardId, String agentName, String purpose, Long budgetMinor,
                                List<String> allowedMerchants, OffsetDateTime expiresAt, boolean singleUse,
                                boolean requireIntentCheck, String mandateHash, OffsetDateTime createdAt) {

        public AgentMandate rules() {
            return new AgentMandate(budgetMinor, allowedMerchants,
                    expiresAt == null ? null : expiresAt.toInstant(), singleUse, requireIntentCheck);
        }
    }

    /** One purchase an agent asked to make, and what the copilot said about it. */
    public record IntentRecord(UUID id, UUID cardId, String mandateHash, String merchantName, String mcc,
                               long amountMinor, String description, String verdict, String reason,
                               String modelUsed, UUID authorizationId, OffsetDateTime createdAt) {
    }

    private final JdbcClient jdbc;

    public AgentMandateRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public void insert(StoredMandate m) {
        jdbc.sql("""
                        INSERT INTO agent_mandates
                            (card_id, agent_name, purpose, budget_minor, allowed_merchants, expires_at,
                             single_use, require_intent_check, mandate_hash, created_at)
                        VALUES (:cardId, :agentName, :purpose, :budget, :merchants, :expiresAt,
                                :singleUse, :requireIntent, :hash, :createdAt)
                        """)
                .param("cardId", m.cardId())
                .param("agentName", m.agentName())
                .param("purpose", m.purpose())
                .param("budget", m.budgetMinor())
                .param("merchants", m.allowedMerchants() == null ? null : m.allowedMerchants().toArray(String[]::new))
                .param("expiresAt", m.expiresAt())
                .param("singleUse", m.singleUse())
                .param("requireIntent", m.requireIntentCheck())
                .param("hash", m.mandateHash())
                .param("createdAt", m.createdAt())
                .update();
    }

    public Optional<StoredMandate> find(UUID cardId) {
        return jdbc.sql("SELECT * FROM agent_mandates WHERE card_id = :cardId")
                .param("cardId", cardId)
                .query((rs, row) -> map(rs))
                .optional();
    }

    public List<StoredMandate> findByCompany(UUID companyId) {
        return jdbc.sql("""
                        SELECT m.* FROM agent_mandates m JOIN cards c ON c.id = m.card_id
                         WHERE c.company_id = :companyId ORDER BY m.created_at DESC
                        """)
                .param("companyId", companyId)
                .query((rs, row) -> map(rs))
                .list();
    }

    public void insertIntent(IntentRecord i) {
        jdbc.sql("""
                        INSERT INTO agent_intents
                            (id, card_id, mandate_hash, merchant_name, mcc, amount_minor, description,
                             verdict, reason, model_used)
                        VALUES (:id, :cardId, :hash, :merchant, :mcc, :amount, :description,
                                :verdict, :reason, :model)
                        """)
                .param("id", i.id())
                .param("cardId", i.cardId())
                .param("hash", i.mandateHash())
                .param("merchant", i.merchantName())
                .param("mcc", i.mcc())
                .param("amount", i.amountMinor())
                .param("description", i.description())
                .param("verdict", i.verdict())
                .param("reason", i.reason())
                .param("model", i.modelUsed())
                .update();
    }

    public void linkIntent(UUID intentId, UUID authorizationId) {
        jdbc.sql("UPDATE agent_intents SET authorization_id = :authId WHERE id = :id")
                .param("authId", authorizationId)
                .param("id", intentId)
                .update();
    }

    public List<IntentRecord> intents(UUID cardId, int limit) {
        return jdbc.sql("SELECT * FROM agent_intents WHERE card_id = :cardId ORDER BY created_at DESC LIMIT :limit")
                .param("cardId", cardId)
                .param("limit", limit)
                .query((rs, row) -> new IntentRecord(
                        rs.getObject("id", UUID.class),
                        rs.getObject("card_id", UUID.class),
                        rs.getString("mandate_hash"),
                        rs.getString("merchant_name"),
                        rs.getString("mcc"),
                        rs.getLong("amount_minor"),
                        rs.getString("description"),
                        rs.getString("verdict"),
                        rs.getString("reason"),
                        rs.getString("model_used"),
                        rs.getObject("authorization_id", UUID.class),
                        rs.getObject("created_at", OffsetDateTime.class)))
                .list();
    }

    // ---- used by the authorization hot path, under the card lock ------------------------------

    public long approvedCount(UUID cardId) {
        return jdbc.sql("SELECT count(*) FROM authorizations WHERE card_id = :cardId AND approved")
                .param("cardId", cardId)
                .query(Long.class)
                .single();
    }

    /** Held plus captured, all time. Like the monthly limit, refunds don't give budget back. */
    public long spentAllTime(UUID cardId) {
        return jdbc.sql("""
                        SELECT COALESCE(sum(held_minor + captured_minor), 0)::bigint
                          FROM authorizations WHERE card_id = :cardId AND approved
                        """)
                .param("cardId", cardId)
                .query(Long.class)
                .single();
    }

    public void stampAuthorization(UUID authorizationId, String mandateHash) {
        jdbc.sql("UPDATE authorizations SET mandate_hash = :hash WHERE id = :id")
                .param("hash", mandateHash)
                .param("id", authorizationId)
                .update();
    }

    private static StoredMandate map(ResultSet rs) throws SQLException {
        Array merchants = rs.getArray("allowed_merchants");
        return new StoredMandate(
                rs.getObject("card_id", UUID.class),
                rs.getString("agent_name"),
                rs.getString("purpose"),
                (Long) rs.getObject("budget_minor"),
                merchants == null ? null : Arrays.asList((String[]) merchants.getArray()),
                rs.getObject("expires_at", OffsetDateTime.class),
                rs.getBoolean("single_use"),
                rs.getBoolean("require_intent_check"),
                rs.getString("mandate_hash"),
                rs.getObject("created_at", OffsetDateTime.class));
    }
}
