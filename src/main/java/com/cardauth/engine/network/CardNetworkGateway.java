package com.cardauth.engine.network;

import com.cardauth.engine.authorization.AdviceResult;
import com.cardauth.engine.authorization.AuthorizationRequest;
import com.cardauth.engine.authorization.AuthorizationResponse;
import com.cardauth.engine.authorization.AuthorizationService;
import com.cardauth.engine.authorization.DeclineReason;
import com.cardauth.engine.authorization.EngineAvailability;
import com.cardauth.engine.authorization.EngineAvailability.EngineOfflineException;
import com.cardauth.engine.authorization.ReusedPaymentIds;
import com.cardauth.engine.authorization.StandInAdvice;
import com.cardauth.engine.error.ApiException;
import com.cardauth.engine.events.LiveEvents;
import com.cardauth.engine.events.SwipeEvent;
import com.cardauth.engine.network.StandInQueue.Queued;
import com.cardauth.engine.network.StandInRules.StandInDecision;
import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

/**
 * Plays the card network's side of the conversation.
 *
 * <p>Normally it just forwards a swipe to our engine. If the engine doesn't answer, it
 * stands in: decides with {@link StandInRules}, answers the merchant straight away, and
 * keeps the decision in a durable {@link StandInQueue}. When the engine comes back, it sends every queued
 * decision as an "advice" and builds the catch-up report.
 */
@Service
public class CardNetworkGateway {

    private static final Logger log = LoggerFactory.getLogger(CardNetworkGateway.class);
    static final String NETWORK_STAND_IN = "network_stand_in";

    /** The answer the merchant got: from our engine, or from the network standing in. */
    public record NetworkResult(AuthorizationResponse engineResponse, StandInResult standIn) {

        public boolean approved() {
            return engineResponse != null ? engineResponse.approved() : standIn.approved();
        }
    }

    /** A decision the network made itself. */
    public record StandInResult(boolean approved, String reason, int queuedAdvices) {
    }

    /** What happened to each queued decision when we caught up. */
    public record Synced(StandInAdvice advice, AdviceResult result) {
    }

    public record CatchUp(Reconciliation report, List<Synced> synced) {
    }

    private final AuthorizationService engine;
    private final EngineAvailability availability;
    private final LiveEvents events;
    private final ReusedPaymentIds reusedIds;
    private final StandInQueue queue;
    private volatile Reconciliation lastReconciliation;

    public CardNetworkGateway(AuthorizationService engine, EngineAvailability availability,
                              LiveEvents events, StandInQueue queue, ReusedPaymentIds reusedIds) {
        this.engine = engine;
        this.availability = availability;
        this.events = events;
        this.queue = queue;
        this.reusedIds = reusedIds;
    }

    // ---- sending swipes ---------------------------------------------------

    /** Sends a swipe to our engine. If the engine is down, the network decides instead. */
    public NetworkResult send(AuthorizationRequest request) {
        try {
            return new NetworkResult(engine.authorize(request), null);
        } catch (EngineOfflineException offline) {
            return new NetworkResult(null, standIn(request));
        }
    }

    private StandInResult standIn(AuthorizationRequest request) {
        long started = System.nanoTime();
        if (!queue.cardExists(request.cardId())) {
            return new StandInResult(false, "Unknown card", queueSize());
        }
        StandInDecision decision = StandInRules.decide(request);
        // Saved before the merchant hears the answer: a yes nobody remembers is lost money
        boolean isNew = queue.add(new StandInAdvice(request, decision.approved(), decision.reason()));
        Queued queued = queue.find(request.networkAuthId()).orElseThrow();
        if (isNew) {
            publishStandIn(queued, millisSince(started));
            publishStatus();
        } else {
            // Sent again: same answer, if it's really the same swipe
            reusedIds.requireSamePayment(queued.advice().request(), request, ReusedPaymentIds.Refused.PAYMENT);
        }
        return new StandInResult(queued.advice().approved(), queued.advice().standInReason(), queueSize());
    }

    // ---- outage control ---------------------------------------------------

    public EngineStatus takeEngineDown() {
        availability.takeOffline();
        log.warn("Engine taken offline: the card network is standing in");
        return publishStatus();
    }

    /**
     * Brings the engine back and sends it every decision the network made meanwhile.
     * Returns the catch-up report and what was recorded for each decision.
     */
    public CatchUp bringEngineBack() {
        OffsetDateTime since = availability.offlineSince();
        availability.bringOnline();
        return catchUp(since);
    }

    /** After a crash or restart: decisions from before it are still waiting in the database. */
    @EventListener(ApplicationReadyEvent.class)
    public void recoverAfterRestart() {
        catchUpOnLeftovers();
    }

    /** Retries what an earlier catch-up couldn't record, and any swipe that slipped in as it finished. */
    @Scheduled(fixedDelay = 30_000, initialDelay = 30_000)
    void catchUpOnLeftovers() {
        if (availability.isOnline() && queue.size() > 0) {
            catchUp(null);
        }
    }

    /**
     * Sends every waiting decision to the engine. Safe to stop anywhere and run again, even on two
     * servers at once: the engine records each payment id once, and each one is counted once.
     */
    private synchronized CatchUp catchUp(OffsetDateTime offlineSince) {
        List<Queued> pending = queue.pending();
        OffsetDateTime since = offlineSince == null && !pending.isEmpty() ? pending.get(0).decidedAt() : offlineSince;
        List<Synced> synced = new ArrayList<>();
        List<Reconciliation.Mismatch> mismatches = new ArrayList<>();
        Map<String, Integer> reasons = new TreeMap<>();
        int approved = 0;
        int agreed = 0;
        int wouldDecline = 0;
        int wouldApprove = 0;
        int failed = 0;
        long fronted = 0;

        for (Queued q : pending) {
            AdviceResult r;
            try {
                r = engine.recordAdvice(q.advice());
            } catch (ApiException e) {
                // The engine understood and said no. Trying again won't help; a person has to look.
                log.warn("Stand-in advice {} can't be recorded: {}", q.networkAuthId(), e.getMessage());
                if (queue.markFailed(q.networkAuthId(), e.getMessage())) {
                    failed++;
                }
                continue;
            } catch (RuntimeException e) {
                log.warn("Stand-in advice {} not recorded yet, will retry: {}", q.networkAuthId(), e.getMessage());
                queue.markForRetry(q.networkAuthId(), e.getMessage());
                continue;
            }
            // A crash right here is fine: it's sent again and the engine gives the same result
            if (!queue.markRecorded(q.networkAuthId())) {
                continue;
            }
            synced.add(new Synced(q.advice(), r));
            if (r.standInApproved()) {
                approved++;
            }
            fronted += r.uncoveredMinor();
            if (r.engineAgrees()) {
                agreed++;
                continue;
            }
            boolean engineApproves = Boolean.TRUE.equals(r.engineWouldApprove());
            if (r.standInApproved() && !engineApproves) {
                wouldDecline++;
                DeclineReason reason = r.engineDeclineReason();
                reasons.merge(reason == null ? "unknown" : reason.dbValue(), 1, Integer::sum);
            } else {
                wouldApprove++;
            }
            AuthorizationRequest req = q.advice().request();
            mismatches.add(new Reconciliation.Mismatch(r.authorizationId(), req.networkAuthId(),
                    req.merchant().name(), req.amountMinor(), q.card().last4(), q.card().cardholderName(),
                    r.standInApproved(), engineApproves, r.engineDeclineReason(), r.uncoveredMinor()));
        }

        List<Reconciliation.Mismatch> newestFirst = new ArrayList<>(mismatches.reversed());
        Reconciliation report = new Reconciliation(since, OffsetDateTime.now(), synced.size(), approved,
                synced.size() - approved, agreed, wouldDecline, wouldApprove, fronted, reasons,
                newestFirst.subList(0, Math.min(50, newestFirst.size())), failed);
        if (!pending.isEmpty() || since != null) {
            lastReconciliation = report;
            events.publish("reconciliation", report);
        }
        log.info("Engine back online: synced {} stand-in decisions, {} disagreements, {} cents fronted",
                synced.size(), wouldDecline + wouldApprove, fronted);
        publishStatus();
        return new CatchUp(report, synced);
    }

    public EngineStatus status() {
        return new EngineStatus(availability.isOnline(), availability.offlineSince(), queueSize(),
                StandInRules.LIMIT_MINOR, StandInRules.BLOCKED_MCCS, lastReconciliation);
    }

    public int queueSize() {
        return queue.size();
    }

    // ---- helpers ------------------------------------------------------------

    private EngineStatus publishStatus() {
        EngineStatus status = status();
        events.publish("engine", status, status.withoutReport());
        return status;
    }

    private void publishStandIn(Queued q, BigDecimal decisionMs) {
        AuthorizationRequest r = q.advice().request();
        boolean approved = q.advice().approved();
        events.publish("stand_in", new SwipeEvent(
                "stand_in", null, r.networkAuthId(), q.card().id(), q.card().last4(), q.card().cardholderName(),
                q.card().companyId(), r.merchant().name(), r.merchant().mcc(), r.amountMinor(), r.currency(),
                approved, approved ? null : DeclineReason.STAND_IN_DECLINED, null, decisionMs, null,
                q.decidedAt(), NETWORK_STAND_IN, null, null, null));
    }

    private static BigDecimal millisSince(long startNanos) {
        return BigDecimal.valueOf(System.nanoTime() - startNanos).movePointLeft(6)
                .setScale(3, java.math.RoundingMode.HALF_UP);
    }
}
