package com.cardauth.engine.authorization;

import com.cardauth.engine.authorization.AuthorizationRepository.AuthorizationView;
import com.cardauth.engine.error.NotFoundException;
import com.cardauth.engine.security.Caller;
import java.util.List;
import java.util.UUID;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** Read-only views for the dashboard. */
@RestController
public class AuthorizationQueryController {

    private final AuthorizationRepository authorizations;

    public AuthorizationQueryController(AuthorizationRepository authorizations) {
        this.authorizations = authorizations;
    }

    /** Recent swipes, newest first, with every rule that was checked ({@code rules_evaluated}). */
    @GetMapping("/authorizations")
    public List<AuthorizationView> recent(
            @RequestParam(name = "card_id", required = false) UUID cardId,
            @RequestParam(name = "company_id", required = false) UUID companyId,
            @RequestParam(name = "limit", defaultValue = "50") int limit) {
        Caller caller = Caller.current();
        UUID company = caller.seesEveryCompany() ? companyId : caller.companyId();
        return authorizations.recent(cardId, company, Math.clamp(limit, 1, 500));
    }

    @GetMapping("/authorizations/{id}")
    public AuthorizationView get(@PathVariable UUID id) {
        return authorizations.findView(id).orElseThrow(() -> new NotFoundException("authorization", id));
    }
}
