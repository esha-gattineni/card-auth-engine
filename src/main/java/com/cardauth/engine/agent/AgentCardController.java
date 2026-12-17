package com.cardauth.engine.agent;

import com.cardauth.engine.agent.AgentCardService.AgentCard;
import com.cardauth.engine.agent.AgentCardService.NewAgentCard;
import com.cardauth.engine.agent.AgentCardService.PurchaseResult;
import com.cardauth.engine.agent.AgentMandateRepository.IntentRecord;
import com.cardauth.engine.authorization.AuthorizationRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;
import java.util.List;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/** Cards for AI agents, and the purchase API agents pay through. See docs/agent-cards.md. */
@RestController
public class AgentCardController {

    private final AgentCardService agents;

    public AgentCardController(AgentCardService agents) {
        this.agents = agents;
    }

    /**
     * @param maxAmountMinor per-purchase limit (the card's normal control)
     * @param allowedMccs    merchant categories (the card's normal control)
     * @param budgetMinor    total the agent may spend on this card
     */
    public record CreateRequest(
            @NotNull UUID companyId,
            @NotBlank @Size(max = 100) String agentName,
            @NotBlank @Size(min = 3, max = 1000) String purpose,
            @Positive Long budgetMinor,
            @Positive Long maxAmountMinor,
            @Size(max = 20) List<@NotBlank @Size(max = 200) String> allowedMerchants,
            @Size(max = 50) List<String> allowedMccs,
            @Positive @Max(24 * 90) Integer expiresInHours,
            Boolean singleUse,
            Boolean requireIntentCheck) {
    }

    public record PurchaseRequest(
            @NotNull @Valid AuthorizationRequest.Merchant merchant,
            @Positive @Max(100_000_000L) long amountMinor,
            @NotBlank @Size(min = 3, max = 2000) String description) {
    }

    @PostMapping("/agent-cards")
    @ResponseStatus(HttpStatus.CREATED)
    public AgentCard create(@Valid @RequestBody CreateRequest r) {
        return agents.create(new NewAgentCard(r.companyId(), r.agentName(), r.purpose(), r.budgetMinor(),
                r.maxAmountMinor(), r.allowedMerchants(), r.allowedMccs(), r.expiresInHours(),
                Boolean.TRUE.equals(r.singleUse()), !Boolean.FALSE.equals(r.requireIntentCheck())));
    }

    @GetMapping("/agent-cards/{id}")
    public AgentCard get(@PathVariable UUID id) {
        return agents.get(id);
    }

    @GetMapping("/companies/{companyId}/agent-cards")
    public List<AgentCard> list(@PathVariable UUID companyId) {
        return agents.listForCompany(companyId);
    }

    /** The agent pays. The copilot checks the description against the mandate, then the card is swiped. */
    @PostMapping("/agent-cards/{id}/purchases")
    public PurchaseResult purchase(@PathVariable UUID id, @Valid @RequestBody PurchaseRequest r) {
        return agents.purchase(id, r.merchant(), r.amountMinor(), r.description().strip());
    }

    /** Every purchase the agent tried, with the copilot's verdict: the verifiable-intent log. */
    @GetMapping("/agent-cards/{id}/intents")
    public List<IntentRecord> intents(@PathVariable UUID id) {
        return agents.intents(id);
    }
}
