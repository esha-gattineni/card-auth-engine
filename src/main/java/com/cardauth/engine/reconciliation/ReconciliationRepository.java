package com.cardauth.engine.reconciliation;

import com.cardauth.engine.authorization.AuthStatus;
import com.cardauth.engine.reconciliation.ReconciliationRules.Facts;
import com.cardauth.engine.reconciliation.ReconciliationRules.Finding;
import com.cardauth.engine.reconciliation.ReconciliationRun.Discrepancy;
import com.cardauth.engine.reconciliation.ReconciliationService.BooksChange;
import com.cardauth.engine.security.Caller;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
class ReconciliationRepository {

    private static final int BATCH = 1_000;

    /** What our books have charged for a clearing id: the original charge plus any corrections. */
    private static final String BOOKED = """
            (COALESCE((SELECT charge.amount_minor FROM captures charge WHERE charge.network_capture_id = %1$s), 0)
             + COALESCE((SELECT sum(fix.correction_minor) FROM discrepancies fix
                          WHERE fix.clearing_id = %1$s AND fix.correction_minor IS NOT NULL), 0))::bigint
            """;

    private static final String SELECT_RUN = """
            SELECT r.*, (SELECT count(*) FROM discrepancies d
                          WHERE d.run_id = r.id AND d.resolved_at IS NULL)::int AS open_discrepancies
              FROM reconciliation_runs r
            """;

    private static final String SELECT_DISCREPANCY = """
            SELECT d.*, a.merchant_name
              FROM discrepancies d LEFT JOIN authorizations a ON a.id = d.authorization_id
            """;

    private final JdbcClient jdbc;
    private final JdbcTemplate batch;

    ReconciliationRepository(JdbcClient jdbc, JdbcTemplate batch) {
        this.jdbc = jdbc;
        this.batch = batch;
    }

    // ---- processing a file ----------------------------------------------

    /** Held until the transaction ends. */
    void lockForProcessing() {
        jdbc.sql("SELECT pg_advisory_xact_lock(hashtext('reconciliation'))").query((rs, row) -> true).single();
    }

    Optional<UUID> findBySha(String sha256) {
        return jdbc.sql("SELECT id FROM reconciliation_runs WHERE file_sha256 = :sha")
                .param("sha", sha256)
                .query(UUID.class)
                .optional();
    }

    UUID insertRun(ClearingFile file, String sha256) {
        return jdbc.sql("""
                        INSERT INTO reconciliation_runs (business_date, cutoff, file_sha256, presentments, presented_minor)
                        VALUES (:date, :cutoff, :sha, :presentments, :total)
                        RETURNING id
                        """)
                .param("date", file.businessDate())
                .param("cutoff", at(file.cutoff()))
                .param("sha", sha256)
                .param("presentments", file.presentments().size())
                .param("total", file.totalMinor())
                .query(UUID.class)
                .single();
    }

    void insertPresentments(UUID runId, List<Presentment> presentments) {
        batch.batchUpdate("""
                INSERT INTO presentments (run_id, clearing_id, network_auth_id, amount_minor) VALUES (?, ?, ?, ?)
                """, presentments, BATCH, (ps, p) -> {
            ps.setObject(1, runId);
            ps.setString(2, p.clearingId());
            ps.setString(3, p.networkAuthId());
            ps.setLong(4, p.amountMinor());
        });
    }

    /** Each clearing record in the file next to what we know about it, in file order. */
    List<Facts> facts(UUID runId) {
        return jdbc.sql("""
                        SELECT p.clearing_id, p.network_auth_id, p.amount_minor,
                               EXISTS (SELECT 1 FROM presentments e
                                        WHERE e.clearing_id = p.clearing_id AND e.id < p.id) AS seen_before,
                               a.id AS authorization_id, a.status::text AS status,
                               COALESCE(a.amount_minor, 0) AS approved_minor,
                               COALESCE(a.currency, 'USD') AS currency,
                        """ + BOOKED.formatted("p.clearing_id") + """
                               AS booked_minor
                          FROM presentments p
                          LEFT JOIN authorizations a ON a.network_auth_id = p.network_auth_id
                         WHERE p.run_id = :runId
                         ORDER BY p.id
                        """)
                .param("runId", runId)
                .query((rs, row) -> {
                    String status = rs.getString("status");
                    return new Facts(
                            new Presentment(rs.getString("clearing_id"), rs.getString("network_auth_id"),
                                    rs.getLong("amount_minor")),
                            rs.getBoolean("seen_before"),
                            rs.getObject("authorization_id", UUID.class),
                            status == null ? null : AuthStatus.fromDb(status),
                            rs.getLong("approved_minor"),
                            rs.getLong("booked_minor"),
                            rs.getString("currency"));
                })
                .list();
    }

    /**
     * Charges in our books that no file has ever mentioned. Looks back to the first day we ever
     * reconciled, so one left out on Monday is still noticed if nobody dealt with it by Friday.
     */
    private static final String UNCLEARED_CHARGES = """
              FROM captures c
              JOIN authorizations a ON a.id = c.authorization_id
             WHERE c.created_at < :cutoff
               AND c.created_at >= LEAST(CAST(:dayStart AS timestamptz), (SELECT min(business_date)::timestamp AT TIME ZONE 'UTC'
                                                       FROM reconciliation_runs))
               AND NOT EXISTS (SELECT 1 FROM presentments p WHERE p.clearing_id = c.network_capture_id)
               AND\s""" + BOOKED.formatted("c.network_capture_id") + " > 0 ";

    List<Finding> chargesNeverCleared(Instant dayStart, Instant cutoff) {
        return jdbc.sql("SELECT c.network_capture_id, a.network_auth_id, a.id, a.amount_minor, a.currency, "
                        + BOOKED.formatted("c.network_capture_id") + " AS booked_minor " + UNCLEARED_CHARGES + """
                           AND NOT EXISTS (SELECT 1 FROM discrepancies d
                                            WHERE d.network_auth_id = a.network_auth_id
                                              AND d.clearing_id = c.network_capture_id AND d.resolved_at IS NULL)
                         ORDER BY c.created_at, c.id
                        """)
                .param("dayStart", at(dayStart))
                .param("cutoff", at(cutoff))
                .query((rs, row) -> ReconciliationRules.chargeNeverCleared(
                        rs.getString("network_capture_id"), rs.getString("network_auth_id"),
                        rs.getObject("id", UUID.class), rs.getLong("amount_minor"),
                        rs.getLong("booked_minor"), rs.getString("currency")))
                .list();
    }

    /** Approvals still holding money after {@code dueDays} that the network never sent anything for. */
    List<Finding> approvalsNeverCleared(Instant cutoff, int dueDays) {
        return jdbc.sql("""
                        SELECT a.id, a.network_auth_id, a.amount_minor, a.currency
                          FROM authorizations a
                         WHERE a.status = 'approved'
                           AND a.created_at < CAST(:cutoff AS timestamptz) - make_interval(days => :dueDays)
                           AND NOT EXISTS (SELECT 1 FROM presentments p WHERE p.network_auth_id = a.network_auth_id)
                           AND NOT EXISTS (SELECT 1 FROM discrepancies d
                                            WHERE d.network_auth_id = a.network_auth_id AND d.resolved_at IS NULL)
                         ORDER BY a.created_at, a.id
                        """)
                .param("cutoff", at(cutoff))
                .param("dueDays", dueDays)
                .query((rs, row) -> ReconciliationRules.approvalNeverCleared(rs.getString("network_auth_id"),
                        rs.getObject("id", UUID.class), rs.getLong("amount_minor"), dueDays, rs.getString("currency")))
                .list();
    }

    List<Presentment> unclearedCharges(Instant dayStart, Instant cutoff) {
        return jdbc.sql("SELECT c.network_capture_id, a.network_auth_id, "
                        + BOOKED.formatted("c.network_capture_id") + " AS booked_minor " + UNCLEARED_CHARGES
                        + " ORDER BY c.created_at, c.id")
                .param("dayStart", at(dayStart))
                .param("cutoff", at(cutoff))
                .query((rs, row) -> new Presentment(rs.getString("network_capture_id"),
                        rs.getString("network_auth_id"), rs.getLong("booked_minor")))
                .list();
    }

    void insertDiscrepancies(UUID runId, List<Finding> findings) {
        batch.batchUpdate("""
                INSERT INTO discrepancies (run_id, kind, clearing_id, network_auth_id, authorization_id,
                                           approved_minor, presented_minor, booked_minor, explanation)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
                """, findings, BATCH, (ps, f) -> {
            ps.setObject(1, runId);
            ps.setString(2, f.kind().dbValue());
            ps.setString(3, f.clearingId());
            ps.setString(4, f.networkAuthId());
            ps.setObject(5, f.authorizationId());
            ps.setObject(6, f.approvedMinor());
            ps.setObject(7, f.presentedMinor());
            ps.setLong(8, f.bookedMinor());
            ps.setString(9, f.explanation());
        });
    }

    void setMatched(UUID runId, int matched) {
        jdbc.sql("UPDATE reconciliation_runs SET matched = :matched WHERE id = :id")
                .param("matched", matched)
                .param("id", runId)
                .update();
    }

    // ---- reading ----------------------------------------------------------

    List<ReconciliationRun> recent(int limit) {
        return jdbc.sql(SELECT_RUN + " ORDER BY r.created_at DESC LIMIT :limit")
                .param("limit", limit)
                .query((rs, row) -> mapRun(rs))
                .list();
    }

    Optional<ReconciliationRun> find(UUID id) {
        return jdbc.sql(SELECT_RUN + " WHERE r.id = :id")
                .param("id", id)
                .query((rs, row) -> mapRun(rs))
                .optional()
                .map(run -> run.with(discrepancies(id)));
    }

    /** Open ones first, at most 100 of each kind so that one noisy kind can't hide the others. */
    private List<Discrepancy> discrepancies(UUID runId) {
        return jdbc.sql("""
                        SELECT * FROM (
                            SELECT d.*, a.merchant_name, row_number() OVER (PARTITION BY d.kind
                                       ORDER BY (d.resolved_at IS NULL) DESC, d.network_auth_id, d.id) AS n
                              FROM discrepancies d LEFT JOIN authorizations a ON a.id = d.authorization_id
                             WHERE d.run_id = :runId) ranked
                         WHERE n <= 100
                         ORDER BY (resolved_at IS NULL) DESC, kind, n
                        """)
                .param("runId", runId)
                .query((rs, row) -> mapDiscrepancy(rs))
                .list();
    }

    Optional<Discrepancy> findDiscrepancy(UUID id) {
        return jdbc.sql(SELECT_DISCREPANCY + " WHERE d.id = :id")
                .param("id", id)
                .query((rs, row) -> mapDiscrepancy(rs))
                .optional();
    }

    // ---- resolving --------------------------------------------------------

    Optional<Discrepancy> lockDiscrepancy(UUID id) {
        return jdbc.sql(SELECT_DISCREPANCY + " WHERE d.id = :id FOR UPDATE OF d")
                .param("id", id)
                .query((rs, row) -> mapDiscrepancy(rs))
                .optional();
    }

    long bookedMinor(String clearingId) {
        return jdbc.sql("SELECT " + BOOKED.formatted(":clearingId"))
                .param("clearingId", clearingId)
                .query(Long.class)
                .single();
    }

    /** Whether the network has sent the missing record since we reported it. */
    boolean hasArrived(Discrepancy missing) {
        return jdbc.sql(missing.clearingId() == null
                        ? "SELECT EXISTS (SELECT 1 FROM presentments WHERE network_auth_id = :id)"
                        : "SELECT EXISTS (SELECT 1 FROM presentments WHERE clearing_id = :id)")
                .param("id", missing.clearingId() == null ? missing.networkAuthId() : missing.clearingId())
                .query(Boolean.class)
                .single();
    }

    /** Ledger transactions for an authorization added by this database transaction (now() is its start time). */
    List<UUID> ledgerTransactionsPostedNow(UUID authorizationId) {
        return jdbc.sql("SELECT id FROM ledger_transactions WHERE reference_id = :id AND created_at = now()")
                .param("id", authorizationId)
                .query(UUID.class)
                .list();
    }

    void resolve(UUID id, Caller by, String note, BooksChange change) {
        jdbc.sql("""
                        UPDATE discrepancies
                           SET resolved_by = :by, resolved_by_user = :user, resolution_note = :note, resolved_at = now(),
                               books_action = :action, correction_minor = :correction,
                               ledger_transaction_ids = CAST(:ledgerIds AS uuid[])
                         WHERE id = :id
                        """)
                .param("by", by.name())
                .param("user", by.userId())
                .param("note", note)
                .param("action", change.action())
                .param("correction", change.correctionMinor())
                .param("ledgerIds", change.ledgerTransactionIds().toArray(UUID[]::new))
                .param("id", id)
                .update();
    }

    // ---- helpers ----------------------------------------------------------

    private static OffsetDateTime at(Instant instant) {
        return instant.atOffset(ZoneOffset.UTC);
    }

    private static ReconciliationRun mapRun(ResultSet rs) throws SQLException {
        return new ReconciliationRun(
                rs.getObject("id", UUID.class),
                rs.getObject("business_date", LocalDate.class),
                rs.getObject("cutoff", OffsetDateTime.class),
                rs.getInt("presentments"),
                rs.getLong("presented_minor"),
                rs.getInt("matched"),
                rs.getInt("open_discrepancies"),
                rs.getObject("created_at", OffsetDateTime.class),
                null);
    }

    private static Discrepancy mapDiscrepancy(ResultSet rs) throws SQLException {
        DiscrepancyKind kind = DiscrepancyKind.fromDb(rs.getString("kind"));
        UUID authorizationId = rs.getObject("authorization_id", UUID.class);
        Long presented = rs.getObject("presented_minor", Long.class);
        long booked = rs.getLong("booked_minor");
        boolean booksDiffer = presented == null || presented != booked;
        return new Discrepancy(
                rs.getObject("id", UUID.class),
                rs.getObject("run_id", UUID.class),
                kind,
                rs.getString("clearing_id"),
                rs.getString("network_auth_id"),
                authorizationId,
                rs.getString("merchant_name"),
                rs.getObject("approved_minor", Long.class),
                presented,
                booked,
                rs.getString("explanation"),
                // Unmatched: no company to charge. Duplicate: the first record already decides the amount.
                booksDiffer && kind != DiscrepancyKind.UNMATCHED_PRESENTMENT
                        && kind != DiscrepancyKind.DUPLICATE_PRESENTMENT,
                rs.getString("resolved_by"),
                rs.getString("resolution_note"),
                rs.getObject("resolved_at", OffsetDateTime.class),
                rs.getString("books_action"),
                rs.getObject("correction_minor", Long.class),
                List.of((UUID[]) rs.getArray("ledger_transaction_ids").getArray()));
    }
}
