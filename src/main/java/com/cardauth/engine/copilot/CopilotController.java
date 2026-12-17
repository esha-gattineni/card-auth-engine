package com.cardauth.engine.copilot;

import com.cardauth.engine.authorization.AuthorizationRepository;
import com.cardauth.engine.authorization.AuthorizationRepository.AuthorizationView;
import com.cardauth.engine.card.Card;
import com.cardauth.engine.card.CardService;
import com.cardauth.engine.copilot.CopilotClient.ExplainRequest;
import com.cardauth.engine.copilot.CopilotClient.Explanation;
import com.cardauth.engine.copilot.CopilotClient.RuleCheckView;
import com.cardauth.engine.copilot.CopilotClient.RuleDraft;
import com.cardauth.engine.copilot.CopilotClient.RuleParseRequest;
import com.cardauth.engine.error.NotFoundException;
import com.cardauth.engine.ledger.CompanyAccounts;
import com.cardauth.engine.ledger.LedgerService;
import com.fasterxml.jackson.databind.JsonNode;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/**
 * The AI copilot for admins and cardholders. Read-only: a draft is never saved here; the
 * dashboard shows it and the admin saves it with {@code PUT /cards/{id}/controls}.
 */
@RestController
public class CopilotController {

    private final CopilotClient copilot;
    private final CardService cards;
    private final LedgerService ledger;
    private final AuthorizationRepository authorizations;

    public CopilotController(CopilotClient copilot, CardService cards, LedgerService ledger,
                             AuthorizationRepository authorizations) {
        this.copilot = copilot;
        this.cards = cards;
        this.ledger = ledger;
        this.authorizations = authorizations;
    }

    public record Status(boolean enabled) {
    }

    public record DraftRequest(@NotBlank @Size(max = 2000) String text) {
    }

    public record ExplainBody(@Pattern(regexp = "cardholder|admin") String audience) {
    }

    @GetMapping("/copilot")
    public Status status() {
        return new Status(copilot.enabled());
    }

    /** Plain-English policy → a controls draft for this card. Not saved. */
    @PostMapping("/cards/{id}/controls/draft")
    public RuleDraft draftControls(@PathVariable UUID id, @Valid @RequestBody DraftRequest request) {
        Card card = cards.get(id);
        String currency = ledger.companyAccounts(card.companyId()).map(CompanyAccounts::currency).orElse("USD");
        return copilot.parseRules(new RuleParseRequest(request.text().strip(), currency, card.controls(),
                card.cardholderName()));
    }

    /** "Why was this declined?" in plain words, from the rules the engine actually checked. */
    @PostMapping("/authorizations/{id}/explanation")
    public Explanation explain(@PathVariable UUID id, @Valid @RequestBody(required = false) ExplainBody body) {
        AuthorizationView a = authorizations.findView(id).orElseThrow(() -> new NotFoundException("authorization", id));
        String audience = body == null || body.audience() == null ? "cardholder" : body.audience();
        return copilot.explain(new ExplainRequest(
                a.approved(),
                a.declineReason() == null ? null : a.declineReason().dbValue(),
                a.amountMinor(), a.currency(), a.merchantName(), a.mcc(), a.cardholderName(),
                checks(a.rulesEvaluated()), a.decidedBy(), audience));
    }

    private static List<RuleCheckView> checks(JsonNode rules) {
        List<RuleCheckView> out = new ArrayList<>();
        if (rules != null && rules.isArray()) {
            for (JsonNode r : rules) {
                out.add(new RuleCheckView(r.path("rule").asText(), r.path("passed").asBoolean(),
                        r.path("detail").asText()));
            }
        }
        return out;
    }
}
