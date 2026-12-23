package com.cardauth.engine.security;

import com.cardauth.engine.error.ApiException;
import com.cardauth.engine.error.NotFoundException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.HandlerInterceptor;
import org.springframework.web.servlet.HandlerMapping;

/**
 * Keeps companies apart. Before any controller runs, looks up which company the thing in the URL
 * belongs to. Someone else's thing gets the same 404 as one that doesn't exist, so an id can't
 * even be tested for existence.
 *
 * <p>Ids that arrive in a body or query string are checked by the controller with
 * {@link #requireCompany} and {@link #requireCard}.
 */
@Component
public class CompanyGuard implements HandlerInterceptor {

    private final JdbcClient jdbc;

    public CompanyGuard(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) {
        var auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth == null || !(auth.getPrincipal() instanceof Caller caller) || caller.seesEveryCompany()) {
            return true; // public endpoints, the bank's staff and the network
        }
        String pattern = (String) request.getAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE);
        if (pattern == null || !pattern.contains("{")) {
            return true;
        }
        @SuppressWarnings("unchecked")
        Map<String, String> variables = (Map<String, String>) request.getAttribute(
                HandlerMapping.URI_TEMPLATE_VARIABLES_ATTRIBUTE);
        String value = variables.getOrDefault("companyId", variables.get("id"));
        UUID id;
        try {
            id = UUID.fromString(String.valueOf(value));
        } catch (IllegalArgumentException e) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "invalid_request", "id is not valid");
        }
        switch (pattern.split("/")[1]) {
            case "companies" -> requireCompany(id);
            case "cards" -> requireCard(id);
            case "authorizations" -> require("authorization", id, """
                    SELECT c.company_id FROM authorizations a JOIN cards c ON c.id = a.card_id WHERE a.id = :id""");
            // A new kind of URL nobody has taught this class about: closed, not open
            default -> throw new ApiException(HttpStatus.FORBIDDEN, "not_allowed", "Your role can't do this");
        }
        return true;
    }

    public void requireCompany(UUID companyId) {
        if (!Caller.current().maySee(companyId)) {
            throw new NotFoundException("company", companyId);
        }
    }

    public void requireCard(UUID cardId) {
        require("card", cardId, "SELECT company_id FROM cards WHERE id = :id");
    }

    private void require(String thing, UUID id, String ownerSql) {
        Caller caller = Caller.current();
        if (caller.seesEveryCompany()) {
            return;
        }
        Optional<UUID> owner = jdbc.sql(ownerSql).param("id", id).query(UUID.class).optional();
        if (owner.isEmpty() || !caller.maySee(owner.get())) {
            throw new NotFoundException(thing, id);
        }
    }
}
