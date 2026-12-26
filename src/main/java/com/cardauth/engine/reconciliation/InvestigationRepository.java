package com.cardauth.engine.reconciliation;

import com.cardauth.engine.reconciliation.Investigation.Evidence;
import com.cardauth.engine.reconciliation.InvestigatorClient.Answer;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
class InvestigationRepository {

    private final JdbcClient jdbc;
    private final ObjectMapper json;

    InvestigationRepository(JdbcClient jdbc, ObjectMapper json) {
        this.jdbc = jdbc;
        this.json = json;
    }

    /** One start at a time, so two clicks can't both slip under the daily limit. */
    void lockForStarting() {
        jdbc.sql("SELECT pg_advisory_xact_lock(hashtext('investigations'))").query((rs, row) -> true).single();
    }

    /** A try the server never finished, because it was restarted, must not block the next one. */
    void giveUpOnStuck(int olderThanSeconds) {
        jdbc.sql("""
                        UPDATE investigations SET status = 'failed', finished_at = now()
                         WHERE status = 'running' AND created_at < now() - make_interval(secs => :seconds)
                        """)
                .param("seconds", olderThanSeconds)
                .update();
    }

    /** The running or finished investigation, not failed tries. */
    Optional<Investigation> current(UUID discrepancyId) {
        return jdbc.sql("SELECT * FROM investigations WHERE discrepancy_id = :id AND status <> 'failed'")
                .param("id", discrepancyId)
                .query((rs, row) -> map(rs))
                .optional();
    }

    List<Investigation> finishedForRun(UUID runId) {
        return jdbc.sql("""
                        SELECT i.* FROM investigations i JOIN discrepancies d ON d.id = i.discrepancy_id
                         WHERE d.run_id = :runId AND i.status = 'done' ORDER BY i.created_at
                        """)
                .param("runId", runId)
                .query((rs, row) -> map(rs))
                .list();
    }

    /** Failed tries count too, since they may have been paid for. */
    int startedToday() {
        return jdbc.sql("""
                        SELECT count(*)::int FROM investigations
                         WHERE created_at >= date_trunc('day', now() AT TIME ZONE 'UTC') AT TIME ZONE 'UTC'
                        """)
                .query(Integer.class)
                .single();
    }

    UUID start(UUID discrepancyId, String askedBy) {
        return jdbc.sql("INSERT INTO investigations (discrepancy_id, asked_by) VALUES (:id, :by) RETURNING id")
                .param("id", discrepancyId)
                .param("by", askedBy)
                .query(UUID.class)
                .single();
    }

    void finish(UUID id, Answer answer) {
        jdbc.sql("""
                        UPDATE investigations
                           SET status = 'done', finished_at = now(), cause = :cause, summary = :summary,
                               evidence = CAST(:evidence AS jsonb), recommendation = :recommendation,
                               model = :model, input_tokens = :input, output_tokens = :output
                         WHERE id = :id AND status = 'running'
                        """)
                .param("cause", answer.cause())
                .param("summary", answer.summary())
                .param("evidence", write(answer.evidence()))
                .param("recommendation", answer.recommendation())
                .param("model", answer.model())
                .param("input", answer.inputTokens())
                .param("output", answer.outputTokens())
                .param("id", id)
                .update();
    }

    void fail(UUID id) {
        jdbc.sql("UPDATE investigations SET status = 'failed', finished_at = now() WHERE id = :id AND status = 'running'")
                .param("id", id)
                .update();
    }

    private String write(List<Evidence> evidence) {
        try {
            return json.writeValueAsString(evidence);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    private Investigation map(ResultSet rs) throws SQLException {
        try {
            return new Investigation(
                    rs.getObject("id", UUID.class),
                    rs.getObject("discrepancy_id", UUID.class),
                    rs.getString("status"),
                    rs.getString("asked_by"),
                    rs.getString("cause"),
                    rs.getString("summary"),
                    json.readValue(rs.getString("evidence"), new TypeReference<List<Evidence>>() { }),
                    rs.getString("recommendation"),
                    rs.getString("model"),
                    rs.getObject("created_at", OffsetDateTime.class));
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }
}
