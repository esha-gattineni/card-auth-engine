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
                                boolean requireIntentCheck, String mandateHash, OffsetDateTime createdAt,
                                Long approvalAboveMinor, Integer maxPurchasesPerHour) {

        public AgentMandate rules() {
            return new AgentMandate(budgetMinor, allowedMerchants,
                    expiresAt == null ? null : expiresAt.toInstant(), singleUse, requireIntentCheck,
                    approvalAboveMinor);
        }
    }

    /**
     * A purchase waiting for a person, because it's over the mandate's approval threshold.
     * {@code status}: pending, approving (being decided right now), approved, declined, expired.
     */
    public record Approval(UUID id, UUID cardId, UUID intentId, String status, String agentName,
                           String merchantName, String mcc, String merchantCountry, long amountMinor,
                           String description, String verdict, String reason, String decidedBy,
                           OffsetDateTime decidedAt, UUID authorizationId, OffsetDateTime expiresAt,
                           OffsetDateTime createdAt, Boolean swipeApproved, String swipeDeclineReason) {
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
                             single_use, require_intent_check, mandate_hash, created_at,
                             approval_above_minor, max_purchases_per_hour)
                        VALUES (:cardId, :agentName, :purpose, :budget, :merchants, :expiresAt,
                                :singleUse, :requireIntent, :hash, :createdAt, :approvalAbove, :perHour)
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
                .param("approvalAbove", m.approvalAboveMinor())
                .param("perHour", m.maxPurchasesPerHour())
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
                rs.getObject("created_at", OffsetDateTime.class),
                (Long) rs.getObject("approval_above_minor"),
                (Integer) rs.getObject("max_purchases_per_hour"));
    }

    // ---- approvals --------------------------------------------------------------------------

    private static final String SELECT_APPROVAL = """
            SELECT ap.id, ap.card_id, ap.intent_id, ap.status, m.agent_name, i.merchant_name, i.mcc,
                   ap.merchant_country, i.amount_minor, i.description, i.verdict, i.reason, ap.decided_by,
                   ap.decided_at, ap.authorization_id, ap.expires_at, ap.created_at,
                   a.approved AS swipe_approved, a.decline_reason AS swipe_decline_reason
              FROM agent_approvals ap
              JOIN agent_intents i ON i.id = ap.intent_id
              JOIN agent_mandates m ON m.card_id = ap.card_id
              LEFT JOIN authorizations a ON a.id = ap.authorization_id
            """;

    public void insertApproval(UUID id, UUID cardId, UUID intentId, String merchantCountry, OffsetDateTime expiresAt) {
        jdbc.sql("""
                        INSERT INTO agent_approvals (id, card_id, intent_id, merchant_country, expires_at)
                        VALUES (:id, :cardId, :intentId, :country, :expiresAt)
                        """)
                .param("id", id)
                .param("cardId", cardId)
                .param("intentId", intentId)
                .param("country", merchantCountry)
                .param("expiresAt", expiresAt)
                .update();
    }

    public Optional<Approval> findApproval(UUID id) {
        return jdbc.sql(SELECT_APPROVAL + " WHERE ap.id = :id")
                .param("id", id)
                .query((rs, row) -> mapApproval(rs))
                .optional();
    }

    /** Newest first. {@code status} null means any. */
    public List<Approval> approvalsForCompany(UUID companyId, String status, int limit) {
        return jdbc.sql(SELECT_APPROVAL + """
                         JOIN cards c ON c.id = ap.card_id
                        WHERE c.company_id = :companyId AND (CAST(:status AS text) IS NULL OR ap.status = :status)
                        ORDER BY ap.created_at DESC LIMIT :limit
                        """)
                .param("companyId", companyId)
                .param("status", status)
                .param("limit", limit)
                .query((rs, row) -> mapApproval(rs))
                .list();
    }

    /**
     * Moves an approval from one status to another, only if it's still in {@code from} and (for a
     * pending one) not expired. Returns false if someone else got there first.
     */
    public boolean claimApproval(UUID id, String from, String to, String decidedBy) {
        return jdbc.sql("""
                        UPDATE agent_approvals
                           SET status = :to, decided_by = COALESCE(:by, decided_by),
                               decided_at = CASE WHEN :to IN ('approved', 'declined', 'expired') THEN now() ELSE decided_at END
                         WHERE id = :id AND status = :from AND (:from <> 'pending' OR expires_at > now())
                        """)
                .param("id", id)
                .param("from", from)
                .param("to", to)
                .param("by", decidedBy)
                .update() == 1;
    }

    public void finishApproval(UUID id, String status, UUID authorizationId) {
        jdbc.sql("""
                        UPDATE agent_approvals SET status = :status, authorization_id = :authId, decided_at = now()
                         WHERE id = :id
                        """)
                .param("id", id)
                .param("status", status)
                .param("authId", authorizationId)
                .update();
    }

    /** Pending approvals past their deadline become expired. */
    public int expireApprovals() {
        return jdbc.sql("""
                        UPDATE agent_approvals SET status = 'expired', decided_at = now()
                         WHERE status = 'pending' AND expires_at <= now()
                        """)
                .update();
    }

    private static Approval mapApproval(ResultSet rs) throws SQLException {
        return new Approval(
                rs.getObject("id", UUID.class),
                rs.getObject("card_id", UUID.class),
                rs.getObject("intent_id", UUID.class),
                rs.getString("status"),
                rs.getString("agent_name"),
                rs.getString("merchant_name"),
                rs.getString("mcc"),
                rs.getString("merchant_country"),
                rs.getLong("amount_minor"),
                rs.getString("description"),
                rs.getString("verdict"),
                rs.getString("reason"),
                rs.getString("decided_by"),
                rs.getObject("decided_at", OffsetDateTime.class),
                rs.getObject("authorization_id", UUID.class),
                rs.getObject("expires_at", OffsetDateTime.class),
                rs.getObject("created_at", OffsetDateTime.class),
                (Boolean) rs.getObject("swipe_approved"),
                rs.getString("swipe_decline_reason"));
    }
}
