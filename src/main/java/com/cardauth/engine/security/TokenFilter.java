package com.cardauth.engine.security;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.List;
import java.util.Optional;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.filter.OncePerRequestFilter;

/** Turns {@code Authorization: Bearer <token>} into a {@link Caller}. No valid token = nobody, and SecurityConfig says 401. */
class TokenFilter extends OncePerRequestFilter {

    private final AccountService accounts;
    private final byte[] networkKeyHash; // null = no network may connect
    private final byte[] investigatorKeyHash; // null = no AI may connect

    TokenFilter(AccountService accounts, String networkApiKey, String investigatorKey) {
        this.accounts = accounts;
        this.networkKeyHash = hashOrNull(networkApiKey);
        this.investigatorKeyHash = hashOrNull(investigatorKey);
    }

    static String bearer(String header) {
        return header != null && header.startsWith("Bearer ") ? header.substring(7).strip() : "";
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        String token = bearer(request.getHeader("Authorization"));
        if (!token.isEmpty()) {
            find(token).ifPresent(caller -> {
                SecurityContext context = SecurityContextHolder.createEmptyContext();
                context.setAuthentication(UsernamePasswordAuthenticationToken.authenticated(
                        caller, null, List.of(new SimpleGrantedAuthority("ROLE_" + caller.role().name()))));
                SecurityContextHolder.setContext(context);
            });
        }
        chain.doFilter(request, response);
    }

    /** Both keys are checked in memory, so signing in adds no database call to a swipe. */
    private Optional<Caller> find(String token) {
        if (networkKeyHash != null && MessageDigest.isEqual(networkKeyHash, hash(token))) {
            return Optional.of(new Caller(null, "Card network", Role.NETWORK, null, null));
        }
        if (investigatorKeyHash != null && MessageDigest.isEqual(investigatorKeyHash, hash(token))) {
            return Optional.of(new Caller(null, "AI investigator", Role.INVESTIGATOR, null, null));
        }
        return accounts.findCaller(token);
    }

    private static byte[] hashOrNull(String key) {
        return key == null || key.isBlank() ? null : hash(key);
    }

    private static byte[] hash(String value) {
        return AccountService.sha256(value).getBytes(StandardCharsets.US_ASCII);
    }
}
