package com.cardauth.engine.authorization;

import com.cardauth.engine.agent.AgentMandateRepository;
import com.cardauth.engine.agent.AgentMandateRepository.StoredMandate;
import com.cardauth.engine.authorization.AuthorizationRepository.Decided;
import com.cardauth.engine.authorization.AuthorizationRepository.LockedCard;
import com.cardauth.engine.authorization.AuthorizationRepository.NewAuthorization;
import com.cardauth.engine.authorization.AuthorizationRepository.ShadowResult;
import com.cardauth.engine.authorization.AuthorizationRules.CardTestingVerdict;
import com.cardauth.engine.authorization.AuthorizationRules.Lookups;
import com.cardauth.engine.authorization.AuthorizationRules.Usage;
import com.cardauth.engine.card.CardControls;
import com.cardauth.engine.card.CardRepository;
import com.cardauth.engine.card.CardStatus;
import com.cardauth.engine.risk.CardTestingDetector;
import com.cardauth.engine.risk.RiskAlert;
import com.cardauth.engine.risk.RiskAlertRepository;
import com.cardauth.engine.authorization.AuthorizationRules.AgentContext;
import com.cardauth.engine.authorization.AuthorizationRules.AgentIntent;
import com.cardauth.engine.authorization.AuthorizationRules.CardState;
import com.cardauth.engine.authorization.AuthorizationRules.Decision;
import com.cardauth.engine.authorization.AuthorizationRules.Swipe;
import com.cardauth.engine.config.AppProperties;
import com.cardauth.engine.error.NotFoundException;
import com.cardauth.engine.events.LiveEvents;
import com.cardauth.engine.events.SwipeEvent;
import com.cardauth.engine.ledger.CompanyAccounts;
import com.cardauth.engine.ledger.LedgerService;
import com.cardauth.engine.ledger.MoneyMovements;
import com.cardauth.engine.money.Money;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * The hot path: decides approve or decline for a swipe. See docs/authorize-flow.md.
 *
 * <p>Lock order, always: card, then the company's available account. That order is
 * what makes simultaneous swipes safe without deadlocks.
 */
@Service
public class AuthorizationService {

    private final AuthorizationRepository authorizations;
    private final LedgerService ledger;
    private final TransactionTemplate tx;
    private final AppProperties properties;
    private final LiveEvents events;
    private final ObjectMapper json;
    private final EngineAvailability availability;
    private final AgentMandateRepository mandates;
    private final CardTestingDetector cardTesting;
    private final RiskAlertRepository alerts;
    private final CardRepository cards;
    private final ReusedPaymentIds reusedIds;

    public AuthorizationService(AuthorizationRepository authorizations, LedgerService ledger,
                                TransactionTemplate tx, AppProperties properties,
                                LiveEvents events, ObjectMapper json, EngineAvailability availability,
                                AgentMandateRepository mandates, CardTestingDetector cardTesting,
                                RiskAlertRepository alerts, CardRepository cards,
                                ReusedPaymentIds reusedIds) {
        this.authorizations = authorizations;
        this.ledger = ledger;
        this.tx = tx;
        this.properties = properties;
        this.events = events;
        this.json = json;
        this.availability = availability;
        this.mandates = mandates;
        this.cardTesting = cardTesting;
        this.alerts = alerts;
        this.cards = cards;
        this.reusedIds = reusedIds;
    }

    /** @param earlier set when this id was already decided; then nothing new was done */
    private record Outcome(AuthorizationResponse response, Decided<AuthorizationResponse> earlier, LockedCard card) {
    }

    public AuthorizationResponse authorize(AuthorizationRequest request) {
        return authorize(request, null);
    }

    /**
     * @param intent the copilot's verdict on an AI agent's purchase, when the swipe came through
     *               the agent purchase API; null for ordinary network swipes
     */
    public AuthorizationResponse authorize(AuthorizationRequest request, AgentIntent intent) {
        return authorize(request, intent, null);
    }

    /**
     * @param approvedBy who approved an agent's purchase, when its mandate needs a person's approval
     */
    public AuthorizationResponse authorize(AuthorizationRequest request, AgentIntent intent, String approvedBy) {
        availability.requireOnline(); // during the outage demo: 503, so the network stands in
        long startNanos = System.nanoTime();

        // Fast path for a duplicate swipe: no locks needed, same answer as before
        Optional<Decided<AuthorizationResponse>> existing = authorizations.findResponse(request.networkAuthId());
        if (existing.isPresent()) {
            return repeatAnswer(request, existing.get());
        }

        Outcome outcome;
        try {
            outcome = tx.execute(status -> decide(request, intent, approvedBy, startNanos));
        } catch (DuplicateKeyException race) {
            // The same network_auth_id was decided by another request at the same moment.
            // Our transaction rolled back (including any hold); return the winner's answer.
            return repeatAnswer(request, authorizations.findResponse(request.networkAuthId()).orElseThrow(() -> race));
        }
        if (outcome.earlier() != null) {
            return repeatAnswer(request, outcome.earlier());
        }
        publishDecision(request, outcome.card(), outcome.response()); // only after commit: tell the dashboards
        return outcome.response();
    }

    /** The id was decided before: same payment gets the same answer, a different one is refused. */
    private AuthorizationResponse repeatAnswer(AuthorizationRequest request, Decided<AuthorizationResponse> earlier) {
        reusedIds.requireSamePayment(earlier.request(), request, ReusedPaymentIds.Refused.PAYMENT);
        publishDuplicate(request, earlier.answer());
        return earlier.answer();
    }

    private Outcome decide(AuthorizationRequest request, AgentIntent intent, String approvedBy, long startNanos) {
        // Lock 1: the card. Serializes swipes on this card (monthly limit can't be raced).
        LockedCard card = authorizations.lockCard(request.cardId())
                .orElseThrow(() -> new NotFoundException("card", request.cardId()));

        // Re-check after the lock: this swipe's twin may have just finished
        Optional<Decided<AuthorizationResponse>> twin = authorizations.findResponse(request.networkAuthId());
        if (twin.isPresent()) {
            return new Outcome(null, twin.get(), card);
        }

        // Lock 2 (the company's money) is only taken if every earlier rule passed
        Optional<StoredMandate> mandate = mandates.find(card.id());
        CardTestingVerdict[] testing = new CardTestingVerdict[1];
        Supplier<CardTestingVerdict> testingCheck = () -> testing[0] = cardTesting.check(
                card.id(), request.merchant().name(), request.amountMinor());
        Inputs inputs = new Inputs(card);
        Decision decision = evaluate(card.controls(), card, request, mandate, intent, approvedBy, inputs,
                testingCheck, () -> ledger.lockAvailableBalance(card.companyId()));

        // Shadow draft: same swipe, same moment, draft rules. Records an answer, decides nothing.
        // Runs before the hold so it sees the same balance the live rules saw.
        ShadowResult shadow = null;
        if (card.shadow() != null) {
            Decision draft = evaluate(card.shadow().controls(), card, request, mandate, intent, approvedBy, inputs,
                    () -> testing[0], () -> ledger.availableBalance(card.companyId()));
            shadow = new ShadowResult(card.shadow().version(), draft.approved(), draft.declineReason());
        }

        UUID authorizationId = UUID.randomUUID();
        long held = 0;
        if (decision.approved()) {
            CompanyAccounts accounts = ledger.companyAccounts(card.companyId()).orElseThrow();
            ledger.post(MoneyMovements.hold(accounts, Money.of(request.amountMinor(), request.currency()), authorizationId));
            held = request.amountMinor();
        }

        long availableAfter = ledger.availableBalance(card.companyId());
        BigDecimal decisionMs = millisSince(startNanos);
        AuthorizationResponse response = new AuthorizationResponse(
                authorizationId, decision.approved(), decision.declineReason(), availableAfter, decisionMs);

        authorizations.insert(new NewAuthorization(
                authorizationId, request, decision.approved(), decision.declineReason(), held,
                toJson(decision.checks()), decisionMs, availableAfter, properties.holdExpiryDays(),
                NewAuthorization.ISSUER, null, null, 0, card.controlsVersion(), shadow));
        mandate.ifPresent(m -> mandates.stampAuthorization(authorizationId, m.mandateHash()));

        if (decision.declineReason() == DeclineReason.SUSPECTED_CARD_TESTING && testing[0] != null) {
            reactToCardTesting(card, request, testing[0]);
        }
        return new Outcome(response, null, card);
    }

    /** A card under test is frozen; a merchant used for testing gets one alert per burst. */
    private void reactToCardTesting(LockedCard card, AuthorizationRequest request, CardTestingVerdict verdict) {
        String merchant = request.merchant().name();
        UUID alertId = null;
        if (verdict.scope() == CardTestingVerdict.Scope.CARD) {
            cards.updateStatus(card.id(), CardStatus.FROZEN); // the card row is already locked
            alertId = alerts.insert(RiskAlert.CARD, card.id(), card.companyId(), merchant, verdict.detail(), "card_frozen");
        } else if (!alerts.merchantAlertedSince(merchant, cardTesting.windowMinutes())) {
            alertId = alerts.insert(RiskAlert.MERCHANT, card.id(), null, merchant, verdict.detail(), "merchant_blocked");
        }
        if (alertId != null) {
            alerts.find(alertId).ifPresent(alert -> events.publishAfterCommit("risk_alert", alert));
        }
    }

    /**
     * Lookups shared by the live rules and the shadow draft for one swipe, so the draft
     * doesn't run the same queries twice.
     */
    private final class Inputs {

        private final LockedCard card;
        private final Map<Integer, Usage> usage = new HashMap<>();
        private Long spentThisMonth;
        private Long approvedSoFar;
        private Long spentAllTime;

        Inputs(LockedCard card) {
            this.card = card;
        }

        long spentThisMonth() {
            if (spentThisMonth == null) {
                spentThisMonth = authorizations.spentThisMonth(card.id());
            }
            return spentThisMonth;
        }

        Usage usage(int windowMinutes) {
            return usage.computeIfAbsent(windowMinutes, w -> authorizations.usage(card.id(), w));
        }

        long approvedSoFar() {
            if (approvedSoFar == null) {
                approvedSoFar = mandates.approvedCount(card.id());
            }
            return approvedSoFar;
        }

        long spentAllTime() {
            if (spentAllTime == null) {
                spentAllTime = mandates.spentAllTime(card.id());
            }
            return spentAllTime;
        }
    }

    private Decision evaluate(CardControls controls, LockedCard card, AuthorizationRequest request,
                              Optional<StoredMandate> mandate, AgentIntent intent, String approvedBy, Inputs inputs,
                              Supplier<CardTestingVerdict> testing, LongSupplier availableBalance) {
        AgentContext agent = mandate
                .map(m -> new AgentContext(m.rules(), intent, Instant.now(),
                        inputs::approvedSoFar, inputs::spentAllTime, approvedBy))
                .orElse(null);
        return AuthorizationRules.evaluate(
                new CardState(card.status(), controls),
                new Swipe(request.amountMinor(), request.currency(), request.merchant().mcc(), request.merchant().name()),
                currency -> properties.supportsCurrency(currency) && currency.equals(card.companyCurrency()),
                new Lookups(inputs::spentThisMonth, availableBalance, inputs::usage, testing, agent));
    }

    // ---- stand-in advice: catching up after an outage ---------------------

    /**
     * Records a decision the card network made on our behalf while the engine was down.
     *
     * <p>The network's answer is final: an approval is honoured even if the card was frozen
     * or the company was short. We also run our own rules to say whether we'd have agreed,
     * and if the company didn't have the money, the shortfall is fronted from the stand-in
     * exposure account so the books stay exact. Safe to repeat: same payment, same result.
     * An advice whose id belongs to a different payment can't be recorded (409) and is flagged
     * for a person to review, because the merchant already has the network's answer.
     */
    public AdviceResult recordAdvice(StandInAdvice advice) {
        AuthorizationRequest request = advice.request();
        Optional<Decided<AdviceResult>> existing = authorizations.findAdviceResult(request.networkAuthId());
        if (existing.isPresent()) {
            return repeatAdvice(request, existing.get());
        }
        long startNanos = System.nanoTime();
        AdviceOutcome outcome;
        try {
            outcome = tx.execute(status -> recordAdviceLocked(advice, startNanos));
        } catch (DuplicateKeyException race) {
            return repeatAdvice(request, authorizations.findAdviceResult(request.networkAuthId()).orElseThrow(() -> race));
        }
        if (outcome.earlier() != null) {
            return repeatAdvice(request, outcome.earlier());
        }
        publishAdvice(request, outcome.card(), outcome.result());
        return outcome.result();
    }

    private AdviceResult repeatAdvice(AuthorizationRequest request, Decided<AdviceResult> earlier) {
        reusedIds.requireSamePayment(earlier.request(), request, ReusedPaymentIds.Refused.ADVICE);
        return earlier.answer();
    }

    /** @param earlier set when this id was already recorded; then nothing new was done */
    private record AdviceOutcome(AdviceResult result, Decided<AdviceResult> earlier, LockedCard card) {
    }

    private AdviceOutcome recordAdviceLocked(StandInAdvice advice, long startNanos) {
        AuthorizationRequest request = advice.request();
        LockedCard card = authorizations.lockCard(request.cardId())
                .orElseThrow(() -> new NotFoundException("card", request.cardId()));
        Optional<Decided<AdviceResult>> twin = authorizations.findAdviceResult(request.networkAuthId());
        if (twin.isPresent()) {
            return new AdviceOutcome(null, twin.get(), card);
        }

        // What would our own engine have said? (Takes the same locks, in the same order.)
        Optional<StoredMandate> mandate = mandates.find(card.id());
        Decision engine = evaluate(card.controls(), card, request, mandate, null, null, new Inputs(card),
                null, () -> ledger.lockAvailableBalance(card.companyId()));
        List<AuthorizationRules.RuleCheck> checks = new ArrayList<>(engine.checks());
        checks.add(new AuthorizationRules.RuleCheck("stand_in", advice.approved(),
                advice.approved()
                        ? "Approved by the card network while our engine was offline"
                        : "Declined by the card network while our engine was offline"
                                + (advice.standInReason() == null ? "" : ": " + advice.standInReason())));

        UUID authorizationId = UUID.randomUUID();
        long held = 0;
        long covered = 0;
        long uncovered = 0;
        if (advice.approved()) {
            long available = ledger.lockAvailableBalance(card.companyId());
            covered = Math.max(0, Math.min(available, request.amountMinor()));
            uncovered = request.amountMinor() - covered;
            CompanyAccounts accounts = ledger.companyAccounts(card.companyId()).orElseThrow();
            ledger.post(MoneyMovements.standInHold(accounts, ledger.standInExposure(),
                    Money.of(request.amountMinor(), request.currency()), covered, authorizationId));
            held = request.amountMinor();
        }

        long availableAfter = ledger.availableBalance(card.companyId());
        authorizations.insert(new NewAuthorization(
                authorizationId, request, advice.approved(),
                advice.approved() ? null : DeclineReason.STAND_IN_DECLINED,
                held, toJson(checks), millisSince(startNanos), availableAfter, properties.holdExpiryDays(),
                NewAuthorization.NETWORK_STAND_IN, engine.approved(), engine.declineReason(), uncovered,
                card.controlsVersion(), null));
        mandate.ifPresent(m -> mandates.stampAuthorization(authorizationId, m.mandateHash()));

        AdviceResult result = new AdviceResult(authorizationId, request.networkAuthId(), advice.approved(),
                engine.approved(), engine.declineReason(), covered, uncovered);
        return new AdviceOutcome(result, null, card);
    }

    private void publishAdvice(AuthorizationRequest request, LockedCard card, AdviceResult result) {
        events.publish("advice", new SwipeEvent(
                "advice", result.authorizationId(), request.networkAuthId(),
                card.id(), card.last4(), card.cardholderName(), card.companyId(),
                request.merchant().name(), request.merchant().mcc(), request.amountMinor(), request.currency(),
                result.standInApproved(), result.standInApproved() ? null : DeclineReason.STAND_IN_DECLINED,
                result.standInApproved() ? AuthStatus.APPROVED : AuthStatus.DECLINED,
                null, null, OffsetDateTime.now(),
                NewAuthorization.NETWORK_STAND_IN, result.engineWouldApprove(), result.engineDeclineReason(),
                result.uncoveredMinor()));
    }

    private void publishDecision(AuthorizationRequest request, LockedCard card, AuthorizationResponse response) {
        events.publish("authorization", new SwipeEvent(
                "authorization", response.authorizationId(), request.networkAuthId(),
                card.id(), card.last4(), card.cardholderName(), card.companyId(),
                request.merchant().name(), request.merchant().mcc(), request.amountMinor(), request.currency(),
                response.approved(), response.declineReason(),
                response.approved() ? AuthStatus.APPROVED : AuthStatus.DECLINED,
                response.decisionMs(), response.availableAfterMinor(), OffsetDateTime.now()));
    }

    private void publishDuplicate(AuthorizationRequest request, AuthorizationResponse original) {
        events.publish("duplicate", new SwipeEvent(
                "duplicate", original.authorizationId(), request.networkAuthId(),
                request.cardId(), null, null, null,
                request.merchant().name(), request.merchant().mcc(), request.amountMinor(), request.currency(),
                original.approved(), original.declineReason(), null,
                original.decisionMs(), original.availableAfterMinor(), OffsetDateTime.now()));
    }

    private String toJson(List<AuthorizationRules.RuleCheck> checks) {
        try {
            return json.writeValueAsString(checks);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    static BigDecimal millisSince(long startNanos) {
        return BigDecimal.valueOf(System.nanoTime() - startNanos)
                .movePointLeft(6)
                .setScale(3, RoundingMode.HALF_UP);
    }
}
