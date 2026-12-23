package com.cardauth.engine.settlement;

import com.cardauth.engine.settlement.SettlementRun.SettlementBreak;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
class SettlementRepository {

    private static final String SELECT_RUN = """
            SELECT r.*, (SELECT count(*) FROM settlement_breaks b
                          WHERE b.run_id = r.id AND b.resolved_at IS NULL)::int AS open_breaks
              FROM settlement_runs r
            """;

    private final JdbcClient jdbc;

    SettlementRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /** Everything our books say went through the network from {@code from} up to, not including, {@code to}. */
    List<SettlementLine> ourLines(Instant from, Instant to) {
        return jdbc.sql("""
                        SELECT 'CHARGE' AS type, network_capture_id AS network_id, amount_minor, created_at
                          FROM captures WHERE created_at >= :from AND created_at < :to
                        UNION ALL
                        SELECT 'REFUND', network_refund_id, amount_minor, created_at
                          FROM refunds WHERE created_at >= :from AND created_at < :to
                        UNION ALL
                        SELECT 'CHARGEBACK', 'cb_' || id, amount_minor, resolved_at
                          FROM disputes WHERE status = 'won' AND resolved_at >= :from AND resolved_at < :to
                         ORDER BY created_at, network_id
                        """)
                .param("from", from.atOffset(ZoneOffset.UTC))
                .param("to", to.atOffset(ZoneOffset.UTC))
                .query((rs, row) -> new SettlementLine(SettlementLine.Type.valueOf(rs.getString("type")),
                        rs.getString("network_id"), rs.getLong("amount_minor")))
                .list();
    }

    /** @return the new run's id, or empty if this exact file was already processed */
    Optional<UUID> insertRun(SettlementFile file, String sha256, List<SettlementLine> ours, int matched) {
        return jdbc.sql("""
                        INSERT INTO settlement_runs (business_date, cutoff, file_sha256, file_lines, file_total_minor,
                                                     our_lines, our_total_minor, matched)
                        VALUES (:date, :cutoff, :sha, :fileLines, :fileTotal, :ourLines, :ourTotal, :matched)
                        ON CONFLICT (file_sha256) DO NOTHING
                        RETURNING id
                        """)
                .param("date", file.businessDate())
                .param("cutoff", file.cutoff().atOffset(ZoneOffset.UTC))
                .param("sha", sha256)
                .param("fileLines", file.lines().size())
                .param("fileTotal", SettlementLine.total(file.lines()))
                .param("ourLines", ours.size())
                .param("ourTotal", SettlementLine.total(ours))
                .param("matched", matched)
                .query((rs, row) -> rs.getObject("id", UUID.class))
                .optional();
    }

    void insertBreak(UUID runId, SettlementMatcher.Break b) {
        jdbc.sql("""
                        INSERT INTO settlement_breaks (run_id, kind, line_type, network_id, file_minor, our_minor)
                        VALUES (:runId, :kind, :type, :networkId, :fileMinor, :ourMinor)
                        """)
                .param("runId", runId)
                .param("kind", b.kind().dbValue())
                .param("type", b.type().dbValue())
                .param("networkId", b.networkId())
                .param("fileMinor", b.fileMinor())
                .param("ourMinor", b.ourMinor())
                .update();
    }

    Optional<UUID> findBySha(String sha256) {
        return jdbc.sql("SELECT id FROM settlement_runs WHERE file_sha256 = :sha")
                .param("sha", sha256)
                .query((rs, row) -> rs.getObject("id", UUID.class))
                .optional();
    }

    List<SettlementRun> recent(int limit) {
        return jdbc.sql(SELECT_RUN + " ORDER BY r.created_at DESC LIMIT :limit")
                .param("limit", limit)
                .query((rs, row) -> mapRun(rs))
                .list();
    }

    Optional<SettlementRun> find(UUID id) {
        return jdbc.sql(SELECT_RUN + " WHERE r.id = :id")
                .param("id", id)
                .query((rs, row) -> mapRun(rs))
                .optional()
                .map(run -> run.with(breaks(id)));
    }

    private List<SettlementBreak> breaks(UUID runId) {
        return jdbc.sql("""
                        SELECT * FROM settlement_breaks WHERE run_id = :runId
                         ORDER BY (resolved_at IS NULL) DESC, kind, network_id
                         LIMIT 500
                        """)
                .param("runId", runId)
                .query((rs, row) -> new SettlementBreak(
                        rs.getObject("id", UUID.class),
                        rs.getString("kind"),
                        rs.getString("line_type"),
                        rs.getString("network_id"),
                        rs.getObject("file_minor", Long.class),
                        rs.getObject("our_minor", Long.class),
                        rs.getString("resolved_by"),
                        rs.getString("resolution"),
                        rs.getObject("resolved_at", OffsetDateTime.class)))
                .list();
    }

    Optional<UUID> runOfBreak(UUID breakId) {
        return jdbc.sql("SELECT run_id FROM settlement_breaks WHERE id = :id")
                .param("id", breakId)
                .query((rs, row) -> rs.getObject("run_id", UUID.class))
                .optional();
    }

    /** @return false if it was already resolved */
    boolean resolve(UUID breakId, String by, String resolution) {
        return jdbc.sql("""
                        UPDATE settlement_breaks
                           SET resolved_by = :by, resolution = :resolution, resolved_at = now()
                         WHERE id = :id AND resolved_at IS NULL
                        """)
                .param("by", by)
                .param("resolution", resolution)
                .param("id", breakId)
                .update() == 1;
    }

    private static SettlementRun mapRun(ResultSet rs) throws SQLException {
        return new SettlementRun(
                rs.getObject("id", UUID.class),
                rs.getObject("business_date", LocalDate.class),
                rs.getObject("cutoff", OffsetDateTime.class),
                rs.getInt("file_lines"),
                rs.getLong("file_total_minor"),
                rs.getInt("our_lines"),
                rs.getLong("our_total_minor"),
                rs.getInt("matched"),
                rs.getInt("open_breaks"),
                rs.getObject("created_at", OffsetDateTime.class),
                null);
    }
}
