package com.cardauth.engine.security;

import com.cardauth.engine.error.ApiException;
import com.fasterxml.jackson.annotation.JsonInclude;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.stereotype.Service;

/** People who can sign in, and the tokens they get. */
@Service
public class AccountService {

    static final Duration LOGIN_TTL = Duration.ofHours(12);

    /** The token is shown once, here. Only its hash is stored. */
    public record Session(String token, OffsetDateTime expiresAt, Role role, String name,
                          @JsonInclude(JsonInclude.Include.NON_NULL) UUID companyId) {
    }

    public record User(UUID id, String email, String name, Role role, UUID companyId) {
    }

    private record Login(User user, String passwordHash) {
    }

    private final JdbcClient jdbc;
    private final BCryptPasswordEncoder passwords = new BCryptPasswordEncoder();
    private final SecureRandom random = new SecureRandom();
    /** Checked when the email is unknown, so both failures take equally long. */
    private final String nobodysHash = passwords.encode(UUID.randomUUID().toString());

    public AccountService(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public Session login(String email, String password) {
        Optional<Login> found = findByEmail(email);
        String hash = found.map(Login::passwordHash).orElse(null);
        boolean matches = passwords.matches(password, hash == null ? nobodysHash : hash);
        if (hash == null || !matches) {
            throw new ApiException(HttpStatus.UNAUTHORIZED, "wrong_login", "Wrong email or password");
        }
        return open(found.get().user());
    }

    /** Signs in without a password. Only for the demo's visitor accounts. */
    public Session loginWithoutPassword(String email) {
        Login found = findByEmail(email).filter(l -> l.passwordHash() == null)
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "demo_user_not_found", "No such demo user"));
        return open(found.user());
    }

    private Session open(User user) {
        byte[] bytes = new byte[32];
        random.nextBytes(bytes);
        String token = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
        OffsetDateTime expires = OffsetDateTime.now().plus(LOGIN_TTL);
        jdbc.sql("INSERT INTO app_sessions (token_hash, user_id, expires_at) VALUES (:hash, :user, :expires)")
                .param("hash", sha256(token)).param("user", user.id()).param("expires", expires)
                .update();
        return new Session(token, expires, user.role(), user.name(), user.companyId());
    }

    public Optional<Caller> findCaller(String token) {
        return jdbc.sql("""
                        SELECT u.id, u.name, u.role, u.company_id, s.expires_at
                          FROM app_sessions s JOIN app_users u ON u.id = s.user_id
                         WHERE s.token_hash = :hash AND s.expires_at > now()
                        """)
                .param("hash", sha256(token))
                .query((rs, row) -> new Caller(
                        rs.getObject("id", UUID.class),
                        rs.getString("name"),
                        Role.fromDb(rs.getString("role")),
                        rs.getObject("company_id", UUID.class),
                        rs.getObject("expires_at", OffsetDateTime.class)))
                .optional();
    }

    public void logout(String token) {
        jdbc.sql("DELETE FROM app_sessions WHERE token_hash = :hash").param("hash", sha256(token)).update();
    }

    /** With a company: that company's finance admin. Without: the bank's own staff. */
    public User createUser(String email, String name, String password, UUID companyId) {
        // bcrypt only reads 72 bytes, so a longer password is refused rather than cut
        if (password != null && password.getBytes(StandardCharsets.UTF_8).length > 72) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "invalid_request",
                    "password is too long. Accented letters and emoji count as more than one character");
        }
        Role role = companyId == null ? Role.ISSUER_ADMIN : Role.FINANCE_ADMIN;
        try {
            UUID id = jdbc.sql("""
                            INSERT INTO app_users (email, name, password_hash, role, company_id)
                            VALUES (:email, :name, :hash, :role, :company) RETURNING id
                            """)
                    .param("email", email.strip()).param("name", name.strip())
                    .param("hash", password == null ? null : passwords.encode(password))
                    .param("role", role.dbValue()).param("company", companyId)
                    .query(UUID.class).single();
            return new User(id, email.strip(), name.strip(), role, companyId);
        } catch (DuplicateKeyException e) {
            throw new ApiException(HttpStatus.CONFLICT, "email_taken", "This email already has an account");
        } catch (DataIntegrityViolationException e) {
            throw new ApiException(HttpStatus.NOT_FOUND, "company_not_found", "No company with id " + companyId);
        }
    }

    /** Demo visitors don't count: they can't sign in once demo mode is off. */
    boolean hasRealUsers() {
        return jdbc.sql("SELECT EXISTS (SELECT 1 FROM app_users WHERE password_hash IS NOT NULL)").query(Boolean.class).single();
    }

    List<User> usersWithoutPassword() {
        return jdbc.sql("""
                        SELECT id, email, name, role, company_id, password_hash FROM app_users
                         WHERE password_hash IS NULL ORDER BY company_id NULLS FIRST
                        """).query((rs, row) -> map(rs).user()).list();
    }

    private Optional<Login> findByEmail(String email) {
        return jdbc.sql("""
                        SELECT id, email, name, role, company_id, password_hash FROM app_users
                         WHERE lower(email) = lower(:email)
                        """).param("email", email.strip()).query((rs, row) -> map(rs)).optional();
    }

    private static Login map(java.sql.ResultSet rs) throws java.sql.SQLException {
        return new Login(new User(rs.getObject("id", UUID.class), rs.getString("email"), rs.getString("name"),
                Role.fromDb(rs.getString("role")), rs.getObject("company_id", UUID.class)),
                rs.getString("password_hash"));
    }

    /** For when a demo is turned into something real: visitors who are still signed in are signed out. */
    void signOutDemoUsers() {
        jdbc.sql("DELETE FROM app_sessions WHERE user_id IN (SELECT id FROM app_users WHERE password_hash IS NULL)").update();
    }

    @Scheduled(fixedDelay = 3_600_000)
    void deleteExpiredSessions() {
        jdbc.sql("DELETE FROM app_sessions WHERE expires_at < now()").update();
    }

    static String sha256(String value) {
        try {
            return HexFormat.of().formatHex(
                    MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
