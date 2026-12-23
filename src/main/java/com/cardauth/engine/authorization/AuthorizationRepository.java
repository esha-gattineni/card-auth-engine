package com.cardauth.engine.authorization;

import com.cardauth.engine.card.CardControls;
import com.cardauth.engine.card.CardRepository;
import com.cardauth.engine.card.CardStatus;
import com.cardauth.engine.card.ShadowRules;
import com.cardauth.engine.authorization.AuthorizationRules.Usage;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.math.BigDecimal;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
public class AuthorizationRepository {

    /** The card as the authorization code needs it, read under a row lock. */
    public record LockedCard(
            UUID id,
            UUID companyId,
            String cardholderName,
            String last4,
            CardStatus status,
            CardControls controls,
            String companyCurrency,
            int controlsVersion,
            ShadowRules shadow) {
    }

    /** An authorization's money state, read under a row lock for captures, reversals, refunds, expiry. */
    public record AuthorizationRecord(
            UUID id,
            UUID cardId,
            UUID companyId,
            long amountMinor,
            String currency,
            AuthStatus status,
            long heldMinor,
            long capturedMinor,
            long refundedMinor,
            long uncoveredMinor) {
    }

    /** Everything the dashboard shows about a swipe. */
    public record AuthorizationView(
            UUID id,
            String networkAuthId,
            UUID cardId,
            String cardLast4,
            String cardholderName,
            UUID companyId,
            String companyName,
            long amountMinor,
            String currency,
            String merchantName,
            String mcc,
            String merchantCountry,
            boolean approved,
            AuthStatus status,
            DeclineReason declineReason,
            long heldMinor,
            long capturedMinor,
            long refundedMinor,
            JsonNode rulesEvaluated,
            BigDecimal decisionMs,
            Long availableAfterMinor,
            String decidedBy,
            Boolean engineWouldApprove,
            DeclineReason engineDeclineReason,
            long uncoveredMinor,
            OffsetDateTime expiresAt,
            OffsetDateTime createdAt,
            Integer controlsVersion,
            Integer shadowVersion,
            Boolean shadowApproved,
            DeclineReason shadowDeclineReason) {
    }

    public record NewAuthorization(
            UUID id,
            AuthorizationRequest request,
            boolean approved,
            DeclineReason declineReason,
            long heldMinor,
            String rulesJson,
            BigDecimal decisionMs,
            long availableAfterMinor,
            int holdExpiryDays,
            String decidedBy,
            Boolean engineWouldApprove,
            DeclineReason engineDeclineReason,
            long uncoveredMinor,
            Integer controlsVersion,
            ShadowResult shadow) {

        public static final String ISSUER = "issuer";
        public static final String NETWORK_STAND_IN = "network_stand_in";
    }

    /** What the shadow draft would have decided. */
    public record ShadowResult(int version, boolean approved, DeclineReason declineReason) {
    }

    /** An earlier answer together with the payment it was given for. */
    public record Decided<T>(AuthorizationRequest request, UUID companyId, T answer) {
    }

    private final JdbcClient jdbc;
    private final ObjectMapper json;

    public AuthorizationRepository(JdbcClient jdbc, ObjectMapper json) {
        this.jdbc = jdbc;
        this.json = json;
    }

    // ---- authorize ----------------------------------------------------

    /** Check the payment is the same one before repeating the answer: see {@link ReusedPaymentIds}. */
    public Optional<Decided<AuthorizationResponse>> findResponse(String networkAuthId) {
        return jdbc.sql("""
                        SELECT id, approved, decline_reason, available_after_minor, decision_ms,
                               network_auth_id, card_id, amount_minor, currency, merchant_name, mcc, merchant_country,
                               (SELECT company_id FROM cards c WHERE c.id = card_id) AS company_id
                          FROM authorizations
                         WHERE network_auth_id = :networkAuthId
                        """)
                .param("networkAuthId", networkAuthId)
                .query((rs, row) -> new Decided<>(mapRequest(rs), rs.getObject("company_id", UUID.class), new AuthorizationResponse(
                        rs.getObject("id", UUID.class),
                        rs.getBoolean("approved"),
                        DeclineReason.fromDb(rs.getString("decline_reason")),
                        rs.getLong("available_after_minor"),
                        rs.getBigDecimal("decision_ms"))))
                .optional();
    }

    /** The stored result of a stand-in advice, so a re-sent advice gets the same answer. */
    public Optional<Decided<AdviceResult>> findAdviceResult(String networkAuthId) {
        return jdbc.sql("""
                        SELECT id, network_auth_id, approved, engine_would_approve, engine_decline_reason,
                               uncovered_minor,
                               card_id, amount_minor, currency, merchant_name, mcc, merchant_country,
                               (SELECT company_id FROM cards c WHERE c.id = card_id) AS company_id
                          FROM authorizations
                         WHERE network_auth_id = :networkAuthId
                        """)
                .param("networkAuthId", networkAuthId)
                .query((rs, row) -> {
                    boolean wouldApprove = rs.getBoolean("engine_would_approve");
                    Boolean wouldApproveOrNull = rs.wasNull() ? null : wouldApprove;
                    long uncovered = rs.getLong("uncovered_minor");
                    boolean approved = rs.getBoolean("approved");
                    return new Decided<>(mapRequest(rs), rs.getObject("company_id", UUID.class), new AdviceResult(
                            rs.getObject("id", UUID.class),
                            rs.getString("network_auth_id"),
                            approved,
                            wouldApproveOrNull,
                            DeclineReason.fromDb(rs.getString("engine_decline_reason")),
                            approved ? rs.getLong("amount_minor") - uncovered : 0,
                            uncovered));
                })
                .optional();
    }

    /** Lock #1 of every swipe: the card. Two swipes on the same card are decided one at a time. */
    public Optional<LockedCard> lockCard(UUID cardId) {
        return jdbc.sql("""
                        SELECT c.id, c.company_id, c.cardholder_name, c.last4, c.status::text AS status,
                               cc.per_txn_limit_minor, cc.monthly_limit_minor, cc.allowed_mccs, cc.blocked_mccs,
                               cc.velocity::text AS velocity, cc.version,
                               cc.shadow_controls::text AS shadow_controls, cc.shadow_version, cc.shadow_started_at,
                               av.currency AS company_currency
                          FROM cards c
                          LEFT JOIN card_controls cc ON cc.card_id = c.id
                          JOIN accounts av ON av.company_id = c.company_id AND av.kind = 'company_available'
                         WHERE c.id = :cardId
                           FOR UPDATE OF c
                        """)
                .param("cardId", cardId)
                .query((rs, row) -> new LockedCard(
                        rs.getObject("id", UUID.class),
                        rs.getObject("company_id", UUID.class),
                        rs.getString("cardholder_name"),
                        rs.getString("last4"),
                        CardStatus.fromDb(rs.getString("status")),
                        CardRepository.mapControls(rs),
                        rs.getString("company_currency"),
                        rs.getInt("version"),
                        CardRepository.mapShadow(rs)))
                .optional();
    }

    /** Approved swipes on the card in the last {@code windowMinutes}, and their total. Under the card lock. */
    public Usage usage(UUID cardId, int windowMinutes) {
        return jdbc.sql("""
                        SELECT count(*) AS n, COALESCE(sum(amount_minor), 0)::bigint AS total
                          FROM authorizations
                         WHERE card_id = :cardId AND approved
                           AND created_at > now() - make_interval(mins => :window)
                        """)
                .param("cardId", cardId)
                .param("window", windowMinutes)
                .query((rs, row) -> new Usage(rs.getLong("n"), rs.getLong("total")))
                .single();
    }

    public long spentThisMonth(UUID cardId) {
        return jdbc.sql("SELECT spent_minor FROM card_spend_this_month WHERE card_id = :cardId")
                .param("cardId", cardId)
                .query((rs, row) -> rs.getLong("spent_minor"))
                .optional()
                .orElse(0L);
    }

    public void insert(NewAuthorization a) {
        AuthorizationRequest r = a.request();
        jdbc.sql("""
                        INSERT INTO authorizations
                            (id, network_auth_id, card_id, amount_minor, currency,
                             merchant_name, mcc, merchant_country,
                             approved, status, decline_reason, held_minor,
                             rules_evaluated, decision_ms, available_after_minor, expires_at,
                             decided_by, engine_would_approve, engine_decline_reason, uncovered_minor,
                             controls_version, shadow_version, shadow_approved, shadow_decline_reason)
                        VALUES
                            (:id, :networkAuthId, :cardId, :amount, :currency,
                             :merchantName, :mcc, :merchantCountry,
                             :approved, CAST(:status AS auth_status), :declineReason, :held,
                             CAST(:rules AS jsonb), :decisionMs, :availableAfter,
                             CASE WHEN :approved THEN now() + make_interval(days => :expiryDays) END,
                             :decidedBy, :engineWouldApprove, :engineDeclineReason, :uncovered,
                             :controlsVersion, :shadowVersion, :shadowApproved, :shadowDeclineReason)
                        """)
                .param("id", a.id())
                .param("networkAuthId", r.networkAuthId())
                .param("cardId", r.cardId())
                .param("amount", r.amountMinor())
                .param("currency", r.currency())
                .param("merchantName", r.merchant().name())
                .param("mcc", r.merchant().mcc())
                .param("merchantCountry", r.merchant().country())
                .param("approved", a.approved())
                .param("status", (a.approved() ? AuthStatus.APPROVED : AuthStatus.DECLINED).dbValue())
                .param("declineReason", a.declineReason() == null ? null : a.declineReason().dbValue())
                .param("held", a.heldMinor())
                .param("rules", a.rulesJson())
                .param("decisionMs", a.decisionMs())
                .param("availableAfter", a.availableAfterMinor())
                .param("expiryDays", a.holdExpiryDays())
                .param("decidedBy", a.decidedBy())
                .param("engineWouldApprove", a.engineWouldApprove())
                .param("engineDeclineReason", a.engineDeclineReason() == null ? null : a.engineDeclineReason().dbValue())
                .param("uncovered", a.uncoveredMinor())
                .param("controlsVersion", a.controlsVersion())
                .param("shadowVersion", a.shadow() == null ? null : a.shadow().version())
                .param("shadowApproved", a.shadow() == null ? null : a.shadow().approved())
                .param("shadowDeclineReason", a.shadow() == null || a.shadow().declineReason() == null ? null
                        : a.shadow().declineReason().dbValue())
                .update();
    }

    // ---- captures, reversals, refunds, expiry ------------------------

    private static final String SELECT_RECORD = """
            SELECT a.id, a.card_id, c.company_id, a.amount_minor, a.currency, a.status::text AS status,
                   a.held_minor, a.captured_minor, a.refunded_minor, a.uncovered_minor
              FROM authorizations a
              JOIN cards c ON c.id = a.card_id
            """;

    public Optional<AuthorizationRecord> lockAuthorization(UUID id) {
        return jdbc.sql(SELECT_RECORD + " WHERE a.id = :id FOR UPDATE OF a")
                .param("id", id)
                .query((rs, row) -> mapRecord(rs))
                .optional();
    }

    public Optional<AuthorizationRecord> findRecord(UUID id) {
        return jdbc.sql(SELECT_RECORD + " WHERE a.id = :id")
                .param("id", id)
                .query((rs, row) -> mapRecord(rs))
                .optional();
    }

    /** Open holds past their expiry. SKIP LOCKED lets several workers run without blocking each other. */
    public List<AuthorizationRecord> lockExpiredHolds(int limit) {
        return jdbc.sql(SELECT_RECORD + """
                         WHERE a.status IN ('approved', 'partially_captured')
                           AND a.expires_at < now()
                         ORDER BY a.expires_at
                         LIMIT :limit
                           FOR UPDATE OF a SKIP LOCKED
                        """)
                .param("limit", limit)
                .query((rs, row) -> mapRecord(rs))
                .list();
    }

    public void updateMoney(UUID id, AuthStatus status, long held, long captured, long refunded, long uncovered) {
        jdbc.sql("""
                        UPDATE authorizations
                           SET status = CAST(:status AS auth_status),
                               held_minor = :held,
                               captured_minor = :captured,
                               refunded_minor = :refunded,
                               uncovered_minor = :uncovered,
                               updated_at = now()
                         WHERE id = :id
                        """)
                .param("status", status.dbValue())
                .param("held", held)
                .param("captured", captured)
                .param("refunded", refunded)
                .param("uncovered", uncovered)
                .param("id", id)
                .update();
    }

    public record ClearingRecord(UUID id, UUID authorizationId, long amountMinor) {
    }

    /** {@code table} is "captures" or "refunds"; both have the same shape. */
    public Optional<ClearingRecord> findClearing(ClearingTable table, String networkId) {
        return jdbc.sql("SELECT id, authorization_id, amount_minor FROM " + table.tableName()
                        + " WHERE " + table.networkIdColumn() + " = :networkId")
                .param("networkId", networkId)
                .query((rs, row) -> new ClearingRecord(
                        rs.getObject("id", UUID.class),
                        rs.getObject("authorization_id", UUID.class),
                        rs.getLong("amount_minor")))
                .optional();
    }

    public UUID insertClearing(ClearingTable table, UUID authorizationId, String networkId,
                               long amountMinor, UUID ledgerTransactionId) {
        return jdbc.sql("INSERT INTO " + table.tableName()
                        + " (authorization_id, " + table.networkIdColumn() + ", amount_minor, ledger_transaction_id)"
                        + " VALUES (:authorizationId, :networkId, :amount, :ledgerTxnId) RETURNING id")
                .param("authorizationId", authorizationId)
                .param("networkId", networkId)
                .param("amount", amountMinor)
                .param("ledgerTxnId", ledgerTransactionId)
                .query((rs, row) -> rs.getObject("id", UUID.class))
                .single();
    }

    /** Fixed table names only, never user input. */
    public enum ClearingTable {
        CAPTURES("captures", "network_capture_id"),
        REFUNDS("refunds", "network_refund_id");

        private final String tableName;
        private final String networkIdColumn;

        ClearingTable(String tableName, String networkIdColumn) {
            this.tableName = tableName;
            this.networkIdColumn = networkIdColumn;
        }

        String tableName() {
            return tableName;
        }

        String networkIdColumn() {
            return networkIdColumn;
        }
    }

    // ---- dashboard reads ------------------------------------------------

    private static final String SELECT_VIEW = """
            SELECT a.id, a.network_auth_id, a.card_id, c.last4, c.cardholder_name, c.company_id,
                   co.name AS company_name, a.amount_minor, a.currency, a.merchant_name, a.mcc,
                   a.merchant_country, a.approved, a.status::text AS status, a.decline_reason,
                   a.held_minor, a.captured_minor, a.refunded_minor,
                   a.rules_evaluated::text AS rules_evaluated, a.decision_ms, a.available_after_minor,
                   a.decided_by, a.engine_would_approve, a.engine_decline_reason, a.uncovered_minor,
                   a.expires_at, a.created_at, a.controls_version, a.shadow_version, a.shadow_approved,
                   a.shadow_decline_reason
              FROM authorizations a
              JOIN cards c ON c.id = a.card_id
              JOIN companies co ON co.id = c.company_id
            """;

    public Optional<AuthorizationView> findView(UUID id) {
        return jdbc.sql(SELECT_VIEW + " WHERE a.id = :id")
                .param("id", id)
                .query((rs, row) -> mapView(rs))
                .optional();
    }

    /** Newest first. Filters are optional. */
    public List<AuthorizationView> recent(UUID cardId, UUID companyId, int limit) {
        StringBuilder sql = new StringBuilder(SELECT_VIEW);
        List<String> where = new ArrayList<>();
        if (cardId != null) {
            where.add("a.card_id = :cardId");
        }
        if (companyId != null) {
            where.add("c.company_id = :companyId");
        }
        if (!where.isEmpty()) {
            sql.append(" WHERE ").append(String.join(" AND ", where));
        }
        sql.append(" ORDER BY a.created_at DESC LIMIT :limit");

        JdbcClient.StatementSpec statement = jdbc.sql(sql.toString()).param("limit", limit);
        if (cardId != null) {
            statement = statement.param("cardId", cardId);
        }
        if (companyId != null) {
            statement = statement.param("companyId", companyId);
        }
        return statement.query((rs, row) -> mapView(rs)).list();
    }

    // ---- mapping --------------------------------------------------------

    /** The payment exactly as it was first sent. */
    private static AuthorizationRequest mapRequest(ResultSet rs) throws SQLException {
        return new AuthorizationRequest(
                rs.getString("network_auth_id"),
                rs.getObject("card_id", UUID.class),
                rs.getLong("amount_minor"),
                rs.getString("currency"),
                new AuthorizationRequest.Merchant(
                        rs.getString("merchant_name"),
                        rs.getString("mcc"),
                        rs.getString("merchant_country")));
    }

    private static AuthorizationRecord mapRecord(ResultSet rs) throws SQLException {
        return new AuthorizationRecord(
                rs.getObject("id", UUID.class),
                rs.getObject("card_id", UUID.class),
                rs.getObject("company_id", UUID.class),
                rs.getLong("amount_minor"),
                rs.getString("currency"),
                AuthStatus.fromDb(rs.getString("status")),
                rs.getLong("held_minor"),
                rs.getLong("captured_minor"),
                rs.getLong("refunded_minor"),
                rs.getLong("uncovered_minor"));
    }

    private AuthorizationView mapView(ResultSet rs) throws SQLException {
        long availableAfter = rs.getLong("available_after_minor");
        Long availableAfterOrNull = rs.wasNull() ? null : availableAfter;
        boolean wouldApprove = rs.getBoolean("engine_would_approve");
        Boolean wouldApproveOrNull = rs.wasNull() ? null : wouldApprove;
        return new AuthorizationView(
                rs.getObject("id", UUID.class),
                rs.getString("network_auth_id"),
                rs.getObject("card_id", UUID.class),
                rs.getString("last4"),
                rs.getString("cardholder_name"),
                rs.getObject("company_id", UUID.class),
                rs.getString("company_name"),
                rs.getLong("amount_minor"),
                rs.getString("currency"),
                rs.getString("merchant_name"),
                rs.getString("mcc"),
                rs.getString("merchant_country"),
                rs.getBoolean("approved"),
                AuthStatus.fromDb(rs.getString("status")),
                DeclineReason.fromDb(rs.getString("decline_reason")),
                rs.getLong("held_minor"),
                rs.getLong("captured_minor"),
                rs.getLong("refunded_minor"),
                readJson(rs.getString("rules_evaluated")),
                rs.getBigDecimal("decision_ms"),
                availableAfterOrNull,
                rs.getString("decided_by"),
                wouldApproveOrNull,
                DeclineReason.fromDb(rs.getString("engine_decline_reason")),
                rs.getLong("uncovered_minor"),
                rs.getObject("expires_at", OffsetDateTime.class),
                rs.getObject("created_at", OffsetDateTime.class),
                (Integer) rs.getObject("controls_version"),
                (Integer) rs.getObject("shadow_version"),
                (Boolean) rs.getObject("shadow_approved"),
                DeclineReason.fromDb(rs.getString("shadow_decline_reason")));
    }

    private JsonNode readJson(String text) {
        try {
            return json.readTree(text);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Stored rules_evaluated is not valid JSON", e);
        }
    }
}
