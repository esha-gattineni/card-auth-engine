package com.cardauth.engine.security;

import java.time.OffsetDateTime;
import java.util.UUID;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;

/**
 * Who is making this request. Always built from the token, never from anything in the request body.
 *
 * @param companyId the only company this caller may see; null = every company
 * @param expiresAt when the token stops working; null = never (the network's and the investigator's keys)
 */
public record Caller(UUID userId, String name, Role role, UUID companyId, OffsetDateTime expiresAt) {

    public static Caller current() {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth != null && auth.getPrincipal() instanceof Caller caller) {
            return caller;
        }
        throw new IllegalStateException("No signed-in caller: this endpoint must not be public");
    }

    public boolean seesEveryCompany() {
        return companyId == null;
    }

    public boolean maySee(UUID company) {
        return seesEveryCompany() || companyId.equals(company);
    }
}
