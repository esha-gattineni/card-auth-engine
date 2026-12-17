package com.cardauth.engine.card;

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
public class CardRepository {

    private static final String SELECT_CARD = """
            SELECT c.id, c.company_id, c.cardholder_name, c.last4, c.status::text AS status, c.created_at,
                   cc.per_txn_limit_minor, cc.monthly_limit_minor, cc.allowed_mccs, cc.blocked_mccs,
                   cc.velocity::text AS velocity, cc.version,
                   cc.shadow_controls::text AS shadow_controls, cc.shadow_version, cc.shadow_started_at,
                   COALESCE(s.spent_minor, 0) AS spent_minor
              FROM cards c
              LEFT JOIN card_controls cc ON cc.card_id = c.id
              LEFT JOIN card_spend_this_month s ON s.card_id = c.id
            """;

    private final JdbcClient jdbc;

    public CardRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public UUID insert(UUID companyId, String cardholderName, String last4) {
        UUID id = jdbc.sql("""
                        INSERT INTO cards (company_id, cardholder_name, last4)
                        VALUES (:companyId, :name, :last4)
                        RETURNING id
                        """)
                .param("companyId", companyId)
                .param("name", cardholderName)
                .param("last4", last4)
                .query((rs, row) -> rs.getObject("id", UUID.class))
                .single();
        jdbc.sql("INSERT INTO card_controls (card_id) VALUES (:id)").param("id", id).update();
        insertVersion(id, 1, "live", CardControls.NONE, "Card issued");
        return id;
    }

    public Optional<Card> find(UUID id) {
        return jdbc.sql(SELECT_CARD + " WHERE c.id = :id")
                .param("id", id)
                .query((rs, row) -> map(rs))
                .optional();
    }

    public List<Card> findByCompany(UUID companyId) {
        return jdbc.sql(SELECT_CARD + " WHERE c.company_id = :companyId ORDER BY c.created_at")
                .param("companyId", companyId)
                .query((rs, row) -> map(rs))
                .list();
    }

    /** Locks the card row. Returns the current status, or empty if there's no such card. */
    public Optional<CardStatus> lockStatus(UUID id) {
        return jdbc.sql("SELECT status::text AS status FROM cards WHERE id = :id FOR UPDATE")
                .param("id", id)
                .query((rs, row) -> CardStatus.fromDb(rs.getString("status")))
                .optional();
    }

    public void updateStatus(UUID id, CardStatus status) {
        jdbc.sql("UPDATE cards SET status = CAST(:status AS card_status) WHERE id = :id")
                .param("status", status.dbValue())
                .param("id", id)
                .update();
    }

    /** Replaces the live rules with a new version. Call with the card row locked. */
    public void updateControls(UUID id, CardControls controls, int version) {
        jdbc.sql("""
                        UPDATE card_controls
                           SET per_txn_limit_minor = :perTxn,
                               monthly_limit_minor = :monthly,
                               allowed_mccs = CAST(:allowed AS char(4)[]),
                               blocked_mccs = CAST(:blocked AS char(4)[]),
                               velocity = CAST(:velocity AS jsonb),
                               version = :version,
                               updated_at = now()
                         WHERE card_id = :id
                        """)
                .param("perTxn", controls.perTxnLimitMinor())
                .param("monthly", controls.monthlyLimitMinor())
                .param("allowed", toPgArray(controls.allowedMccs()))
                .param("blocked", toPgArray(controls.blockedMccs()))
                .param("velocity", ControlsJson.write(controls.velocity()))
                .param("version", version)
                .param("id", id)
                .update();
    }

    public void setShadow(UUID id, CardControls controls, Integer version) {
        jdbc.sql("""
                        UPDATE card_controls
                           SET shadow_controls = CAST(:controls AS jsonb),
                               shadow_version = :version,
                               shadow_started_at = CASE WHEN CAST(:version AS int) IS NULL THEN NULL ELSE now() END,
                               updated_at = now()
                         WHERE card_id = :id
                        """)
                .param("controls", ControlsJson.write(controls))
                .param("version", version)
                .param("id", id)
                .update();
    }

    // ---- versions --------------------------------------------------------

    /** The next version number for this card's rules. Call with the card row locked. */
    public int nextVersion(UUID cardId) {
        return jdbc.sql("SELECT COALESCE(max(version), 0) + 1 FROM card_control_versions WHERE card_id = :id")
                .param("id", cardId)
                .query(Integer.class)
                .single();
    }

    public void insertVersion(UUID cardId, int version, String kind, CardControls controls, String note) {
        jdbc.sql("""
                        INSERT INTO card_control_versions (card_id, version, kind, controls, note)
                        VALUES (:id, :version, :kind, CAST(:controls AS jsonb), :note)
                        """)
                .param("id", cardId)
                .param("version", version)
                .param("kind", kind)
                .param("controls", ControlsJson.write(controls))
                .param("note", note)
                .update();
    }

    public List<ControlsVersion> versions(UUID cardId) {
        return jdbc.sql("""
                        SELECT version, kind, controls::text AS controls, note, created_at
                          FROM card_control_versions WHERE card_id = :id ORDER BY version DESC
                        """)
                .param("id", cardId)
                .query((rs, row) -> new ControlsVersion(
                        rs.getInt("version"),
                        rs.getString("kind"),
                        ControlsJson.readControls(rs.getString("controls")),
                        rs.getString("note"),
                        rs.getObject("created_at", OffsetDateTime.class)))
                .list();
    }

    public Optional<ControlsVersion> version(UUID cardId, int version) {
        return versions(cardId).stream().filter(v -> v.version() == version).findFirst();
    }

    // ---- mapping helpers (also used by the authorization code) ----------

    static Card map(ResultSet rs) throws SQLException {
        return new Card(
                rs.getObject("id", UUID.class),
                rs.getObject("company_id", UUID.class),
                rs.getString("cardholder_name"),
                rs.getString("last4"),
                CardStatus.fromDb(rs.getString("status")),
                mapControls(rs),
                rs.getInt("version"),
                mapShadow(rs),
                rs.getLong("spent_minor"),
                rs.getObject("created_at", OffsetDateTime.class));
    }

    public static CardControls mapControls(ResultSet rs) throws SQLException {
        return new CardControls(
                nullableLong(rs, "per_txn_limit_minor"),
                nullableLong(rs, "monthly_limit_minor"),
                stringList(rs.getArray("allowed_mccs")),
                stringList(rs.getArray("blocked_mccs")),
                ControlsJson.readVelocity(rs.getString("velocity")));
    }

    /** The shadow draft, from columns named shadow_controls, shadow_version and shadow_started_at. */
    public static ShadowRules mapShadow(ResultSet rs) throws SQLException {
        String controls = rs.getString("shadow_controls");
        if (controls == null) {
            return null;
        }
        return new ShadowRules(ControlsJson.readControls(controls), rs.getInt("shadow_version"),
                rs.getObject("shadow_started_at", OffsetDateTime.class));
    }

    private static Long nullableLong(ResultSet rs, String column) throws SQLException {
        long value = rs.getLong(column);
        return rs.wasNull() ? null : value;
    }

    private static List<String> stringList(Array array) throws SQLException {
        if (array == null) {
            return null;
        }
        Object[] values = (Object[]) array.getArray();
        return Arrays.stream(values).map(v -> v.toString().trim()).toList();
    }

    /**
     * Postgres array literal, e.g. {@code {5734,5817}}. Safe because CardControls
     * already guarantees every value is exactly four digits.
     */
    private static String toPgArray(List<String> values) {
        return values == null ? null : "{" + String.join(",", values) + "}";
    }
}
