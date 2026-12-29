package com.cardauth.engine.security;

import com.cardauth.engine.error.ApiException;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.Locale;
import java.util.function.Supplier;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Slows down password guessing. Wrong sign-ins in the last 15 minutes are counted three ways:
 * one address trying one account, one address trying many accounts, and many addresses trying one
 * account. The last limit is higher, so a stranger can't easily lock someone else out.
 */
@Component
class LoginLimiter {

    static final int PER_ACCOUNT_AND_ADDRESS = 5;
    static final int PER_ADDRESS = 20;
    static final int PER_ACCOUNT = 50;

    private record Counts(int accountAndAddress, int address, int account) {

        boolean overLimit() {
            return accountAndAddress > PER_ACCOUNT_AND_ADDRESS || address > PER_ADDRESS || account > PER_ACCOUNT;
        }
    }

    private final JdbcClient jdbc;

    LoginLimiter(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * Runs {@code login} unless there were too many wrong ones. The attempt is saved before it is
     * counted, so guesses sent at the same instant can't all slip under the limit.
     */
    <T> T attempt(String email, String address, Supplier<T> login) {
        String who = AccountService.sha256(email.strip().toLowerCase(Locale.ROOT));
        String from = network(address);
        long id = jdbc.sql("INSERT INTO login_attempts (email_hash, address) VALUES (:who, :from) RETURNING id")
                .param("who", who).param("from", from).query(Long.class).single();
        if (count(who, from).overLimit()) {
            // Not kept: trying again while blocked doesn't make the wait longer
            jdbc.sql("DELETE FROM login_attempts WHERE id = :id").param("id", id).update();
            throw new ApiException(HttpStatus.TOO_MANY_REQUESTS, "too_many_logins",
                    "Too many wrong sign-ins. Try again in 15 minutes");
        }
        T session = login.get();
        jdbc.sql("DELETE FROM login_attempts WHERE email_hash = :who AND address = :from")
                .param("who", who).param("from", from).update();
        return session;
    }

    private Counts count(String who, String from) {
        return jdbc.sql("""
                        SELECT count(*) FILTER (WHERE email_hash = :who AND address = :from) AS both_same,
                               count(*) FILTER (WHERE address = :from) AS same_address,
                               count(*) FILTER (WHERE email_hash = :who) AS same_account
                          FROM login_attempts
                         WHERE (email_hash = :who OR address = :from) AND at > now() - interval '15 minutes'
                        """)
                .param("who", who).param("from", from)
                .query((rs, row) -> new Counts(rs.getInt(1), rs.getInt(2), rs.getInt(3))).single();
    }

    /** One home or server usually gets a whole /64 of IPv6 addresses, so those count as one. */
    static String network(String address) {
        try {
            if (address.contains(":") && InetAddress.getByName(address) instanceof Inet6Address v6) {
                return HexFormat.of().formatHex(Arrays.copyOf(v6.getAddress(), 8)) + "/64";
            }
        } catch (UnknownHostException e) {
            // not an address we understand: count it as it is
        }
        return address;
    }

    @Scheduled(fixedDelay = 900_000)
    void forgetOldAttempts() {
        jdbc.sql("DELETE FROM login_attempts WHERE at < now() - interval '15 minutes'").update();
    }
}
