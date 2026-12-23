package com.cardauth.engine.payments;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
class BankPaymentRepository {

    private static final String SELECT = """
            SELECT p.*, y.name AS payee_name, y.account_last4
              FROM bank_payments p
              JOIN payees y ON y.id = p.payee_id
            """;

    private final JdbcClient jdbc;

    BankPaymentRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    // ---- payees -----------------------------------------------------------

    Payee insertPayee(UUID companyId, String name, String routingNumber, String accountLast4) {
        return jdbc.sql("""
                        INSERT INTO payees (company_id, name, routing_number, account_last4)
                        VALUES (:companyId, :name, :routing, :last4)
                        RETURNING *
                        """)
                .param("companyId", companyId)
                .param("name", name)
                .param("routing", routingNumber)
                .param("last4", accountLast4)
                .query((rs, row) -> mapPayee(rs))
                .single();
    }

    List<Payee> payees(UUID companyId) {
        return jdbc.sql("SELECT * FROM payees WHERE company_id = :companyId ORDER BY name, created_at")
                .param("companyId", companyId)
                .query((rs, row) -> mapPayee(rs))
                .list();
    }

    /** Locks the payee, so two payments to it at the same instant are counted one after the other. */
    Optional<Payee> lockPayee(UUID id) {
        return jdbc.sql("SELECT * FROM payees WHERE id = :id FOR UPDATE")
                .param("id", id)
                .query((rs, row) -> mapPayee(rs))
                .optional();
    }

    /** Everything sent, or waiting to be sent, to this payee in the last 24 hours. */
    long sentInLastDay(UUID payeeId) {
        return jdbc.sql("""
                        SELECT COALESCE(sum(amount_minor), 0) FROM bank_payments
                         WHERE payee_id = :payeeId
                           AND status NOT IN ('rejected', 'returned')
                           AND created_at > now() - interval '24 hours'
                        """)
                .param("payeeId", payeeId)
                .query(Long.class)
                .single();
    }

    // ---- payments ---------------------------------------------------------

    UUID insert(UUID companyId, UUID payeeId, long amountMinor, String memo, boolean needsApproval, String createdBy) {
        return jdbc.sql("""
                        INSERT INTO bank_payments (company_id, payee_id, amount_minor, memo, status, needs_approval, created_by)
                        VALUES (:companyId, :payeeId, :amount, :memo, 'pending_approval', :needsApproval, :createdBy)
                        RETURNING id
                        """)
                .param("companyId", companyId)
                .param("payeeId", payeeId)
                .param("amount", amountMinor)
                .param("memo", memo)
                .param("needsApproval", needsApproval)
                .param("createdBy", createdBy)
                .query((rs, row) -> rs.getObject("id", UUID.class))
                .single();
    }

    Optional<BankPayment> find(UUID id) {
        return jdbc.sql(SELECT + " WHERE p.id = :id").param("id", id).query((rs, row) -> map(rs)).optional();
    }

    Optional<BankPayment> lock(UUID id) {
        return jdbc.sql(SELECT + " WHERE p.id = :id FOR UPDATE OF p")
                .param("id", id).query((rs, row) -> map(rs)).optional();
    }

    List<BankPayment> forCompany(UUID companyId, int limit) {
        return jdbc.sql(SELECT + """
                         WHERE p.company_id = :companyId
                         ORDER BY (p.status = 'pending_approval') DESC, p.created_at DESC
                         LIMIT :limit
                        """)
                .param("companyId", companyId)
                .param("limit", limit)
                .query((rs, row) -> map(rs))
                .list();
    }

    List<UUID> due(int limit) {
        return jdbc.sql("""
                        SELECT id FROM bank_payments
                         WHERE status = 'processing' AND settle_after <= now()
                         ORDER BY settle_after
                         LIMIT :limit
                        """)
                .param("limit", limit)
                .query((rs, row) -> rs.getObject("id", UUID.class))
                .list();
    }

    /** @param decidedBy the approver, or null when the payment didn't need one */
    void markProcessing(UUID id, String decidedBy, int settleSeconds) {
        jdbc.sql("""
                        UPDATE bank_payments
                           SET status = 'processing',
                               decided_by = :decidedBy,
                               decided_at = CASE WHEN CAST(:decidedBy AS text) IS NULL THEN NULL ELSE now() END,
                               settle_after = now() + make_interval(secs => :seconds)
                         WHERE id = :id
                        """)
                .param("decidedBy", decidedBy)
                .param("seconds", settleSeconds)
                .param("id", id)
                .update();
    }

    void markRejected(UUID id, String decidedBy) {
        jdbc.sql("UPDATE bank_payments SET status = 'rejected', decided_by = :by, decided_at = now() WHERE id = :id")
                .param("by", decidedBy).param("id", id).update();
    }

    void markSettled(UUID id) {
        jdbc.sql("UPDATE bank_payments SET status = 'settled', settled_at = now() WHERE id = :id")
                .param("id", id).update();
    }

    void markReturned(UUID id, String code) {
        jdbc.sql("UPDATE bank_payments SET status = 'returned', return_code = :code, returned_at = now() WHERE id = :id")
                .param("code", code).param("id", id).update();
    }

    private static Payee mapPayee(ResultSet rs) throws SQLException {
        return new Payee(
                rs.getObject("id", UUID.class),
                rs.getObject("company_id", UUID.class),
                rs.getString("name"),
                rs.getString("routing_number"),
                rs.getString("account_last4"),
                rs.getObject("created_at", OffsetDateTime.class));
    }

    private static BankPayment map(ResultSet rs) throws SQLException {
        return new BankPayment(
                rs.getObject("id", UUID.class),
                rs.getObject("company_id", UUID.class),
                rs.getObject("payee_id", UUID.class),
                rs.getString("payee_name"),
                rs.getString("account_last4"),
                rs.getLong("amount_minor"),
                rs.getString("memo"),
                rs.getString("status"),
                rs.getBoolean("needs_approval"),
                rs.getString("created_by"),
                rs.getString("decided_by"),
                rs.getObject("decided_at", OffsetDateTime.class),
                rs.getObject("settle_after", OffsetDateTime.class),
                rs.getObject("settled_at", OffsetDateTime.class),
                rs.getString("return_code"),
                rs.getObject("returned_at", OffsetDateTime.class),
                rs.getObject("created_at", OffsetDateTime.class));
    }
}
