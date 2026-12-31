package com.cardauth.engine.idempotency;

import com.cardauth.engine.error.ApiException;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Optional;
import java.util.function.Supplier;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Makes a request safe to retry: same {@code Idempotency-Key} = same response, work done once.
 *
 * <p>How it works, all in one database transaction:
 * <ol>
 *   <li>Try to insert the key. If another request with the same key is in flight,
 *       Postgres makes us wait until it commits.</li>
 *   <li>Key already there? Return the saved response (or 422 if the body was different).</li>
 *   <li>Otherwise do the work and save the response with the key.</li>
 * </ol>
 * If the work fails, the transaction rolls back and the key is gone, so the client can retry.
 */
@Service
public class IdempotencyService {

    private final JdbcClient jdbc;
    private final ObjectMapper json;

    public IdempotencyService(JdbcClient jdbc, ObjectMapper json) {
        this.jdbc = jdbc;
        this.json = json;
    }

    private record Saved(String requestHash, String responseBody) {
    }

    @Transactional
    public JsonNode execute(String key, String requestFingerprint, Supplier<?> work) {
        String hash = sha256(requestFingerprint);
        int inserted = jdbc.sql("""
                        INSERT INTO idempotency_keys (key, request_hash) VALUES (:key, :hash)
                        ON CONFLICT (key) DO NOTHING
                        """)
                .param("key", key)
                .param("hash", hash)
                .update();

        if (inserted == 0) {
            Saved saved = find(key).orElseThrow();
            if (!saved.requestHash().equals(hash)) {
                throw new ApiException(HttpStatus.UNPROCESSABLE_ENTITY, "idempotency_key_reused",
                        "This Idempotency-Key was already used with a different request body");
            }
            return readJson(saved.responseBody());
        }

        JsonNode response = json.valueToTree(work.get());
        jdbc.sql("""
                        UPDATE idempotency_keys
                           SET response_status = 200, response_body = CAST(:body AS json)
                         WHERE key = :key
                        """)
                .param("body", response.toString())
                .param("key", key)
                .update();
        return response;
    }

    private Optional<Saved> find(String key) {
        return jdbc.sql("SELECT request_hash, response_body::text AS body FROM idempotency_keys WHERE key = :key")
                .param("key", key)
                .query((rs, row) -> new Saved(rs.getString("request_hash"), rs.getString("body")))
                .optional();
    }

    private JsonNode readJson(String body) {
        try {
            return json.readTree(body);
        } catch (JacksonException e) {
            throw new IllegalStateException(e);
        }
    }

    private static String sha256(String value) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
