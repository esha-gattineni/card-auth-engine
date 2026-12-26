package com.cardauth.engine.reconciliation;

import com.cardauth.engine.config.AppProperties;
import com.cardauth.engine.reconciliation.ReconciliationRun.Discrepancy;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

/**
 * What the AI investigator may look at. Every record has an id like {@code network:12}, so its
 * answer can point at exactly what it's based on. Card numbers and cardholder names are left out.
 */
@Repository
@Transactional(readOnly = true)
public class EvidenceRepository {

    /** More than this of anything doesn't help an investigation. */
    private static final int MOST = 20;

    /**
     * The mismatch as it was found, and how our books look now.
     *
     * @param correctionPossible whether "correct our books" would be accepted right now
     */
    public record Case(String id, DiscrepancyKind kind, String clearingId, String networkAuthId,
                       Long approvedMinor, Long presentedMinor, long bookedWhenFoundMinor, long bookedNowMinor,
                       String paymentStatusNow, boolean networkRecordArrivedSince, boolean correctionPossible,
                       String ruleExplanation, OffsetDateTime foundAt) {
    }

    /** @param maxChargeMinor the most the shop may charge in total, with a tip */
    public record Payment(String id, String networkAuthId, boolean approved, String status, String declineReason,
                          long approvedMinor, long maxChargeMinor, long heldMinor, long chargedMinor,
                          long refundedMinor, String merchantName, String merchantCategoryCode, String decidedBy,
                          OffsetDateTime createdAt) {
    }

    /** A charge or refund in our books. */
    public record BookedItem(String id, String kind, String networkId, long amountMinor, OffsetDateTime createdAt) {
    }

    public record NetworkRecord(String id, String clearingId, String networkAuthId, long amountMinor,
                                LocalDate fileDate, OffsetDateTime receivedAt) {
    }

    public record LedgerMove(String id, String kind, long amountMinor, OffsetDateTime createdAt) {
    }

    private static final String NETWORK_RECORD = """
            SELECT 'network:' || p.id AS id, p.clearing_id, p.network_auth_id, p.amount_minor,
                   r.business_date AS file_date, r.created_at AS received_at
              FROM presentments p JOIN reconciliation_runs r ON r.id = p.run_id
            """;

    private final JdbcClient jdbc;
    private final ReconciliationRepository reconciliation;
    private final int overcapturePercent;

    EvidenceRepository(JdbcClient jdbc, ReconciliationRepository reconciliation, AppProperties properties) {
        this.jdbc = jdbc;
        this.reconciliation = reconciliation;
        this.overcapturePercent = properties.overcapturePercent();
    }

    Optional<Case> discrepancy(UUID id) {
        return reconciliation.findDiscrepancy(id).map(d -> {
            boolean arrived = d.kind() == DiscrepancyKind.MISSING_CLEARING && reconciliation.hasArrived(d);
            long bookedNow = d.clearingId() == null ? 0 : reconciliation.bookedMinor(d.clearingId());
            Optional<Payment> payment = findPayment(d.networkAuthId());
            return new Case("case:" + d.id(), d.kind(), d.clearingId(), d.networkAuthId(), d.approvedMinor(),
                    d.presentedMinor(), d.bookedMinor(), bookedNow, payment.map(Payment::status).orElse(null), arrived,
                    d.canCorrectBooks() && !d.isResolved() && !arrived
                            && payment.map(p -> wouldBeAccepted(d, p, bookedNow)).orElse(false),
                    d.explanation(), foundAt(id));
        });
    }

    /** The same conditions as {@link ReconciliationService#resolve} and the charge limits it goes through. */
    private static boolean wouldBeAccepted(Discrepancy d, Payment p, long bookedNow) {
        if (d.clearingId() == null) {
            return p.status().equals("approved") || p.status().equals("partially_captured");
        }
        long change = (d.presentedMinor() == null ? 0 : d.presentedMinor()) - bookedNow;
        long chargedAfter = p.chargedMinor() + change;
        return change > 0 ? chargedAfter <= p.maxChargeMinor() : change < 0 && chargedAfter >= p.refundedMinor();
    }

    List<Object> payment(String networkAuthId) {
        List<Object> found = new ArrayList<>();
        findPayment(networkAuthId).ifPresent(found::add);
        found.addAll(jdbc.sql("""
                        SELECT * FROM (
                            SELECT 'charge:' || c.network_capture_id AS id, 'charge' AS kind,
                                   c.network_capture_id AS network_id, c.amount_minor, c.created_at
                              FROM captures c JOIN authorizations a ON a.id = c.authorization_id
                             WHERE a.network_auth_id = :id
                            UNION ALL
                            SELECT 'refund:' || r.network_refund_id, 'refund', r.network_refund_id, r.amount_minor, r.created_at
                              FROM refunds r JOIN authorizations a ON a.id = r.authorization_id
                             WHERE a.network_auth_id = :id) items
                         ORDER BY created_at, id LIMIT :most
                        """)
                .param("id", networkAuthId)
                .param("most", MOST)
                .query(BookedItem.class)
                .list());
        return found;
    }

    List<NetworkRecord> networkRecords(String id) {
        return jdbc.sql(NETWORK_RECORD + " WHERE p.network_auth_id = :id OR p.clearing_id = :id ORDER BY p.id LIMIT :most")
                .param("id", id)
                .param("most", MOST)
                .query(NetworkRecord.class)
                .list();
    }

    /** One line per money movement. The amount is the total that moved. */
    List<LedgerMove> ledger(String networkAuthId) {
        return jdbc.sql("""
                        SELECT 'ledger:' || t.id AS id, t.kind, t.created_at,
                               (SELECT COALESCE(sum(e.amount_minor), 0)::bigint FROM ledger_entries e
                                 WHERE e.transaction_id = t.id AND e.amount_minor > 0) AS amount_minor
                          FROM ledger_transactions t JOIN authorizations a ON a.id = t.reference_id
                         WHERE a.network_auth_id = :id
                         ORDER BY t.created_at, t.id LIMIT :most
                        """)
                .param("id", networkAuthId)
                .param("most", MOST)
                .query(LedgerMove.class)
                .list();
    }

    /**
     * The other half of this case, if it came under a different payment id: approvals the network
     * never charged, and network records we never approved, for exactly the same amount.
     */
    List<Object> similar(UUID discrepancyId) {
        Discrepancy d = reconciliation.findDiscrepancy(discrepancyId).orElse(null);
        if (d == null) {
            return List.of();
        }
        long amount = d.presentedMinor() != null ? d.presentedMinor()
                : d.approvedMinor() != null ? d.approvedMinor() : d.bookedMinor();
        List<Object> found = new ArrayList<>();
        jdbc.sql("""
                        SELECT a.network_auth_id FROM authorizations a
                         WHERE a.amount_minor = :amount AND a.approved AND a.network_auth_id <> :self
                           AND a.created_at > now() - interval '30 days'
                           AND NOT EXISTS (SELECT 1 FROM presentments p WHERE p.network_auth_id = a.network_auth_id)
                         ORDER BY a.created_at DESC LIMIT 5
                        """)
                .param("amount", amount)
                .param("self", d.networkAuthId())
                .query(String.class)
                .list()
                .forEach(id -> findPayment(id).ifPresent(found::add));
        found.addAll(jdbc.sql(NETWORK_RECORD + """
                         WHERE p.amount_minor = :amount AND p.network_auth_id <> :self
                           AND r.created_at > now() - interval '30 days'
                           AND NOT EXISTS (SELECT 1 FROM authorizations a WHERE a.network_auth_id = p.network_auth_id)
                         ORDER BY p.id DESC LIMIT 5
                        """)
                .param("amount", amount)
                .param("self", d.networkAuthId())
                .query(NetworkRecord.class)
                .list());
        return found;
    }

    private Optional<Payment> findPayment(String networkAuthId) {
        return jdbc.sql("""
                        SELECT 'payment:' || a.network_auth_id AS id, a.network_auth_id, a.approved,
                               a.status::text AS status, a.decline_reason, a.amount_minor AS approved_minor,
                               a.amount_minor * (100 + :percent) / 100 AS max_charge_minor, a.held_minor,
                               a.captured_minor AS charged_minor, a.refunded_minor, a.merchant_name,
                               a.mcc AS merchant_category_code, a.decided_by, a.created_at
                          FROM authorizations a WHERE a.network_auth_id = :id
                        """)
                .param("percent", overcapturePercent)
                .param("id", networkAuthId)
                .query(Payment.class)
                .optional();
    }

    private OffsetDateTime foundAt(UUID id) {
        return jdbc.sql("SELECT created_at FROM discrepancies WHERE id = :id").param("id", id)
                .query(OffsetDateTime.class).single();
    }
}
