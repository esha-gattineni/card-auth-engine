package com.cardauth.engine.agent;

import com.cardauth.engine.agent.AgentMandateRepository.IntentRecord;
import com.cardauth.engine.agent.AgentMandateRepository.StoredMandate;
import com.cardauth.engine.authorization.AuthorizationRequest;
import com.cardauth.engine.authorization.AuthorizationResponse;
import com.cardauth.engine.authorization.AuthorizationRules.AgentIntent;
import com.cardauth.engine.authorization.AuthorizationService;
import com.cardauth.engine.card.Card;
import com.cardauth.engine.card.CardControls;
import com.cardauth.engine.card.CardService;
import com.cardauth.engine.copilot.CopilotClient;
import com.cardauth.engine.copilot.CopilotClient.IntentVerdict;
import com.cardauth.engine.error.ApiException;
import com.cardauth.engine.error.NotFoundException;
import com.cardauth.engine.ledger.CompanyAccounts;
import com.cardauth.engine.ledger.LedgerService;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Agent cards: a virtual card an AI agent can spend under a mandate a human wrote.
 *
 * <p>A purchase goes in two steps. First, outside any lock, the AI copilot judges whether the
 * agent's own description of the purchase fits the mandate's purpose. Then the swipe runs the
 * normal authorization path with that verdict attached, so every deterministic rule (budget,
 * merchant, per-purchase limit, funds) still applies and the receipt shows each check.
 */
@Service
public class AgentCardService {

    private final CardService cards;
    private final AgentMandateRepository mandates;
    private final AuthorizationService authorizations;
    private final CopilotClient copilot;
    private final LedgerService ledger;
    private final ObjectMapper canonicalJson;

    public AgentCardService(CardService cards, AgentMandateRepository mandates, AuthorizationService authorizations,
                            CopilotClient copilot, LedgerService ledger, ObjectMapper json) {
        this.cards = cards;
        this.mandates = mandates;
        this.authorizations = authorizations;
        this.copilot = copilot;
        this.ledger = ledger;
        this.canonicalJson = json.copy().configure(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS, true);
    }

    public record NewAgentCard(UUID companyId, String agentName, String purpose, Long budgetMinor,
                               Long maxAmountMinor, List<String> allowedMerchants, List<String> allowedMccs,
                               Integer expiresInHours, boolean singleUse, boolean requireIntentCheck) {
    }

    public record AgentCard(Card card, StoredMandate mandate) {
    }

    public record PurchaseResult(boolean approved, String declineReason, UUID authorizationId,
                                 Long availableAfterMinor, String intentVerdict, String intentReason,
                                 String modelUsed, String mandateHash) {
    }

    @Transactional
    public AgentCard create(NewAgentCard request) {
        Card card = cards.create(request.companyId(), "Agent: " + request.agentName().strip(), null);
        cards.setControls(card.id(), new CardControls(request.maxAmountMinor(), null, request.allowedMccs(), null));
        OffsetDateTime now = OffsetDateTime.now(ZoneOffset.UTC).truncatedTo(ChronoUnit.MICROS);
        OffsetDateTime expires = request.expiresInHours() == null ? null
                : now.plus(Duration.ofHours(request.expiresInHours()));
        List<String> merchants = request.allowedMerchants() == null || request.allowedMerchants().isEmpty() ? null
                : request.allowedMerchants().stream().map(String::strip).filter(m -> !m.isEmpty()).distinct().toList();
        String hash = hash(card, request, merchants, expires, now);
        StoredMandate mandate = new StoredMandate(card.id(), request.agentName().strip(), request.purpose().strip(),
                request.budgetMinor(), merchants, expires, request.singleUse(), request.requireIntentCheck(),
                hash, now);
        mandates.insert(mandate);
        return new AgentCard(cards.get(card.id()), mandate);
    }

    public AgentCard get(UUID cardId) {
        StoredMandate mandate = mandate(cardId);
        return new AgentCard(cards.get(cardId), mandate);
    }

    public List<AgentCard> listForCompany(UUID companyId) {
        return mandates.findByCompany(companyId).stream().map(m -> new AgentCard(cards.get(m.cardId()), m)).toList();
    }

    public List<IntentRecord> intents(UUID cardId) {
        mandate(cardId);
        return mandates.intents(cardId, 100);
    }

    /** An agent asks to pay. Checked by the copilot, then swiped like any card. */
    public PurchaseResult purchase(UUID cardId, AuthorizationRequest.Merchant merchant, long amountMinor,
                                   String description) {
        StoredMandate mandate = mandate(cardId);
        Card card = cards.get(cardId);
        String currency = ledger.companyAccounts(card.companyId()).map(CompanyAccounts::currency).orElse("USD");

        String verdict = "not_required";
        String reason = null;
        String model = null;
        if (mandate.requireIntentCheck()) {
            if (!copilot.enabled()) {
                verdict = "unavailable";
                reason = "AI copilot is not configured";
            } else {
                try {
                    IntentVerdict result = copilot.checkIntent(
                            new CopilotClient.Mandate(mandate.purpose(), mandate.agentName(),
                                    card.controls() == null ? null : card.controls().perTxnLimitMinor(),
                                    mandate.allowedMerchants(),
                                    card.controls() == null ? null : card.controls().allowedMccs()),
                            new CopilotClient.Purchase(merchant.name(), merchant.mcc(), amountMinor, currency,
                                    description));
                    verdict = result.verdict();
                    reason = result.reason();
                    model = result.modelUsed();
                } catch (ApiException e) {
                    // Fail closed: an agent's purchase needs a verdict, and there isn't one.
                    verdict = "unavailable";
                    reason = e.getMessage();
                }
            }
        }

        UUID intentId = UUID.randomUUID();
        mandates.insertIntent(new IntentRecord(intentId, cardId, mandate.mandateHash(), merchant.name(),
                merchant.mcc(), amountMinor, description, verdict, reason, model, null, null));

        AuthorizationRequest swipe = new AuthorizationRequest("agent_" + intentId, cardId, amountMinor, currency,
                merchant);
        AgentIntent intent = "not_required".equals(verdict) ? null : new AgentIntent(verdict, reason);
        AuthorizationResponse response = authorizations.authorize(swipe, intent);
        mandates.linkIntent(intentId, response.authorizationId());

        return new PurchaseResult(response.approved(),
                response.declineReason() == null ? null : response.declineReason().dbValue(),
                response.authorizationId(), response.availableAfterMinor(), verdict, reason, model,
                mandate.mandateHash());
    }

    private StoredMandate mandate(UUID cardId) {
        return mandates.find(cardId).orElseThrow(() -> {
            cards.get(cardId); // 404 if there is no such card at all
            return new ApiException(HttpStatus.BAD_REQUEST, "not_an_agent_card", "Card " + cardId + " is not an agent card");
        });
    }

    private String hash(Card card, NewAgentCard r, List<String> merchants, OffsetDateTime expires,
                        OffsetDateTime issuedAt) {
        Map<String, Object> mandate = new LinkedHashMap<>();
        mandate.put("card_id", card.id().toString());
        mandate.put("company_id", card.companyId().toString());
        mandate.put("agent_name", r.agentName().strip());
        mandate.put("purpose", r.purpose().strip());
        mandate.put("budget_minor", r.budgetMinor());
        mandate.put("max_amount_minor", r.maxAmountMinor());
        mandate.put("allowed_merchants", merchants);
        mandate.put("allowed_mccs", r.allowedMccs() == null ? null : r.allowedMccs().stream().sorted().toList());
        mandate.put("expires_at", expires == null ? null : expires.toString());
        mandate.put("single_use", r.singleUse());
        mandate.put("require_intent_check", r.requireIntentCheck());
        mandate.put("issued_at", issuedAt.toString());
        try {
            byte[] canonical = canonicalJson.writeValueAsString(mandate).getBytes(StandardCharsets.UTF_8);
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(canonical));
        } catch (JsonProcessingException | NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
