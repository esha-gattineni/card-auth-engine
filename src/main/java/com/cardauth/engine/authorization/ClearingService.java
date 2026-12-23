package com.cardauth.engine.authorization;

import com.cardauth.engine.authorization.AuthorizationRepository.AuthorizationRecord;
import com.cardauth.engine.authorization.AuthorizationRepository.ClearingRecord;
import com.cardauth.engine.authorization.AuthorizationRepository.ClearingTable;
import com.cardauth.engine.config.AppProperties;
import com.cardauth.engine.error.ApiException;
import com.cardauth.engine.error.NotFoundException;
import com.cardauth.engine.events.LiveEvents;
import com.cardauth.engine.events.SwipeEvent;
import com.cardauth.engine.ledger.CompanyAccounts;
import com.cardauth.engine.ledger.LedgerService;
import com.cardauth.engine.ledger.LedgerTransaction;
import com.cardauth.engine.ledger.MoneyMovements;
import com.cardauth.engine.money.Money;
import java.time.OffsetDateTime;
import java.util.Optional;
import java.util.UUID;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Everything that happens to a swipe after it's approved: the final charge (capture),
 * a cancellation (reversal) and refunds. See docs/authorize-flow.md.
 *
 * <p>Each operation locks the authorization row first, then the ledger locks accounts
 * in its fixed order. Captures and refunds are idempotent on the network's own id.
 */
@Service
public class ClearingService {

    /** The state of an authorization after a capture, reversal or refund. */
    public record ClearingResponse(
            UUID id,                 // capture or refund id; null for reversals
            UUID authorizationId,
            long amountMinor,
            AuthStatus status,
            long heldMinor,
            long capturedMinor,
            long refundedMinor) {
    }

    private final AuthorizationRepository authorizations;
    private final LedgerService ledger;
    private final TransactionTemplate tx;
    private final AppProperties properties;
    private final LiveEvents events;

    public ClearingService(AuthorizationRepository authorizations, LedgerService ledger,
                           TransactionTemplate tx, AppProperties properties, LiveEvents events) {
        this.authorizations = authorizations;
        this.ledger = ledger;
        this.tx = tx;
        this.properties = properties;
        this.events = events;
    }

    // ---- capture --------------------------------------------------------

    /**
     * The final charge. Can be lower than the hold (partial shipment) or higher (tip),
     * up to {@code overcapture-percent} above the approved amount in total.
     *
     * @param isFinal true if no more captures will follow, so any leftover hold is released
     */
    public ClearingResponse capture(UUID authorizationId, String networkCaptureId, long amountMinor, boolean isFinal) {
        Optional<ClearingResponse> replay = replay(ClearingTable.CAPTURES, networkCaptureId, authorizationId);
        if (replay.isPresent()) {
            return replay.get();
        }
        ClearingResponse result;
        try {
            result = tx.execute(s -> doCapture(authorizationId, networkCaptureId, amountMinor, isFinal));
        } catch (DuplicateKeyException race) {
            return replay(ClearingTable.CAPTURES, networkCaptureId, authorizationId).orElseThrow(() -> race);
        }
        publish("capture", result);
        return result;
    }

    private ClearingResponse doCapture(UUID authorizationId, String networkCaptureId, long amountMinor, boolean isFinal) {
        AuthorizationRecord auth = lock(authorizationId);
        Optional<ClearingResponse> twin = replay(ClearingTable.CAPTURES, networkCaptureId, authorizationId);
        if (twin.isPresent()) {
            return twin.get();
        }
        if (!auth.status().isOpen()) {
            throw new ApiException(HttpStatus.CONFLICT, "authorization_not_capturable",
                    "Authorization is " + auth.status().dbValue() + " and can't be captured");
        }

        long capturedAfter = Math.addExact(auth.capturedMinor(), amountMinor);
        requireWithinCaptureLimit(auth, capturedAfter);

        long fromHold = Math.min(amountMinor, auth.heldMinor());
        long extra = amountMinor - fromHold; // e.g. the tip above the hold
        CompanyAccounts accounts = accounts(auth);

        // May throw InsufficientFundsException if the tip is more than the company has left.
        // (A real issuer must pay a valid capture anyway; see docs/decisions.md.)
        UUID ledgerTxn = ledger.post(MoneyMovements.capture(accounts, ledger.networkSettlement(),
                money(fromHold, auth), money(extra, auth), authorizationId));

        // A stand-in hold may be partly fronted money. Charges use up the fronted part first;
        // whatever fronted part is left goes back to the exposure account if released.
        long uncoveredAfter = Math.max(0, auth.uncoveredMinor() - fromHold);
        long leftover = auth.heldMinor() - fromHold;
        if (isFinal && leftover > 0) {
            ledger.post(release(accounts, auth, leftover, uncoveredAfter));
            uncoveredAfter = 0;
        }
        long heldAfter = isFinal ? 0 : leftover;
        AuthStatus status = heldAfter == 0 ? AuthStatus.CAPTURED : AuthStatus.PARTIALLY_CAPTURED;

        authorizations.updateMoney(authorizationId, status, heldAfter, capturedAfter, auth.refundedMinor(),
                uncoveredAfter);
        UUID captureId = authorizations.insertClearing(
                ClearingTable.CAPTURES, authorizationId, networkCaptureId, amountMinor, ledgerTxn);
        return new ClearingResponse(captureId, authorizationId, amountMinor, status,
                heldAfter, capturedAfter, auth.refundedMinor());
    }

    private void requireWithinCaptureLimit(AuthorizationRecord auth, long capturedAfter) {
        // Integer math only: amount * (100 + 20) / 100, rounded down
        long maxTotal = Math.multiplyExact(auth.amountMinor(), 100L + properties.overcapturePercent()) / 100;
        if (capturedAfter > maxTotal) {
            throw new ApiException(HttpStatus.UNPROCESSABLE_ENTITY, "over_capture_limit",
                    "Capture would exceed " + (100 + properties.overcapturePercent())
                            + "% of the authorized amount (max " + Money.of(maxTotal, auth.currency()) + " in total)");
        }
    }

    // ---- corrections after reconciliation -------------------------------

    /** Locks the authorization until the caller's transaction ends. True if it still holds money. */
    @Transactional(propagation = Propagation.MANDATORY)
    public boolean lockAndCheckOpen(UUID authorizationId) {
        return lock(authorizationId).status().isOpen();
    }

    /**
     * Changes what an authorization was charged by adding a new ledger entry; the old ones stay.
     * Only for a person resolving a reconciliation discrepancy.
     *
     * @param changeMinor positive to charge more, negative to give back
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public void correctCharge(UUID authorizationId, long changeMinor) {
        AuthorizationRecord auth = lock(authorizationId);
        long capturedAfter = Math.addExact(auth.capturedMinor(), changeMinor);
        if (changeMinor > 0) {
            requireWithinCaptureLimit(auth, capturedAfter);
        }
        if (capturedAfter < auth.refundedMinor()) {
            throw new ApiException(HttpStatus.CONFLICT, "already_refunded",
                    "Part of this charge was already refunded, so it can't be given back again");
        }
        ledger.post(MoneyMovements.clearingCorrection(
                accounts(auth), ledger.networkSettlement(), money(changeMinor, auth), authorizationId));
        AuthStatus status = auth.status().isOpen() ? auth.status()
                : capturedAfter == 0 ? AuthStatus.REVERSED : AuthStatus.CAPTURED;
        authorizations.updateMoney(authorizationId, status, auth.heldMinor(), capturedAfter,
                auth.refundedMinor(), auth.uncoveredMinor());
    }

    // ---- reversal -------------------------------------------------------

    /** The merchant cancels before charging: release whatever is still held. Safe to repeat. */
    public ClearingResponse reverse(UUID authorizationId) {
        ClearingResponse result = tx.execute(s -> {
            AuthorizationRecord auth = lock(authorizationId);
            if (auth.status() == AuthStatus.DECLINED) {
                throw new ApiException(HttpStatus.CONFLICT, "authorization_declined",
                        "A declined authorization has nothing to reverse");
            }
            if (!auth.status().isOpen()) {
                return stateOf(auth, null, 0); // already reversed, captured or expired
            }
            long released = auth.heldMinor();
            if (released > 0) {
                ledger.post(release(accounts(auth), auth, released, auth.uncoveredMinor()));
            }
            AuthStatus status = auth.capturedMinor() == 0 ? AuthStatus.REVERSED : AuthStatus.CAPTURED;
            authorizations.updateMoney(authorizationId, status, 0, auth.capturedMinor(), auth.refundedMinor(), 0);
            return new ClearingResponse(null, authorizationId, released, status,
                    0, auth.capturedMinor(), auth.refundedMinor());
        });
        publish("reversal", result);
        return result;
    }

    // ---- refund ---------------------------------------------------------

    /** The merchant gives money back. Can't refund more than was captured. */
    public ClearingResponse refund(UUID authorizationId, String networkRefundId, long amountMinor) {
        Optional<ClearingResponse> replay = replay(ClearingTable.REFUNDS, networkRefundId, authorizationId);
        if (replay.isPresent()) {
            return replay.get();
        }
        ClearingResponse result;
        try {
            result = tx.execute(s -> {
                AuthorizationRecord auth = lock(authorizationId);
                Optional<ClearingResponse> twin = replay(ClearingTable.REFUNDS, networkRefundId, authorizationId);
                if (twin.isPresent()) {
                    return twin.get();
                }
                long refundedAfter = Math.addExact(auth.refundedMinor(), amountMinor);
                if (refundedAfter > auth.capturedMinor()) {
                    throw new ApiException(HttpStatus.UNPROCESSABLE_ENTITY, "refund_exceeds_captured",
                            "Can't refund " + money(amountMinor, auth) + ": only "
                                    + money(auth.capturedMinor() - auth.refundedMinor(), auth) + " is refundable");
                }
                UUID ledgerTxn = ledger.post(MoneyMovements.refund(
                        accounts(auth), ledger.networkSettlement(), money(amountMinor, auth), authorizationId));
                authorizations.updateMoney(authorizationId, auth.status(), auth.heldMinor(),
                        auth.capturedMinor(), refundedAfter, auth.uncoveredMinor());
                UUID refundId = authorizations.insertClearing(
                        ClearingTable.REFUNDS, authorizationId, networkRefundId, amountMinor, ledgerTxn);
                return new ClearingResponse(refundId, authorizationId, amountMinor, auth.status(),
                        auth.heldMinor(), auth.capturedMinor(), refundedAfter);
            });
        } catch (DuplicateKeyException race) {
            return replay(ClearingTable.REFUNDS, networkRefundId, authorizationId).orElseThrow(() -> race);
        }
        publish("refund", result);
        return result;
    }

    // ---- helpers --------------------------------------------------------

    /** If this network id was already processed, return the same result instead of doing it again. */
    private Optional<ClearingResponse> replay(ClearingTable table, String networkId, UUID authorizationId) {
        Optional<ClearingRecord> existing = authorizations.findClearing(table, networkId);
        if (existing.isEmpty()) {
            return Optional.empty();
        }
        ClearingRecord record = existing.get();
        if (!record.authorizationId().equals(authorizationId)) {
            throw new ApiException(HttpStatus.CONFLICT, "network_id_reused",
                    networkId + " was already used for a different authorization");
        }
        AuthorizationRecord auth = authorizations.findRecord(authorizationId).orElseThrow();
        return Optional.of(stateOf(auth, record.id(), record.amountMinor()));
    }

    private AuthorizationRecord lock(UUID authorizationId) {
        return authorizations.lockAuthorization(authorizationId)
                .orElseThrow(() -> new NotFoundException("authorization", authorizationId));
    }

    private CompanyAccounts accounts(AuthorizationRecord auth) {
        return ledger.companyAccounts(auth.companyId()).orElseThrow();
    }

    /** Releases part of a hold, returning any fronted money to the exposure account first. */
    private LedgerTransaction release(CompanyAccounts accounts, AuthorizationRecord auth, long amount, long fronted) {
        return releaseOf(ledger, accounts, auth, amount, fronted);
    }

    static LedgerTransaction releaseOf(LedgerService ledger, CompanyAccounts accounts, AuthorizationRecord auth,
                                       long amount, long fronted) {
        long toExposure = Math.min(amount, fronted);
        return toExposure == 0
                ? MoneyMovements.releaseHold(accounts, money(amount, auth), auth.id())
                : MoneyMovements.releaseHold(accounts, ledger.standInExposure(), money(amount, auth), toExposure, auth.id());
    }

    private static Money money(long cents, AuthorizationRecord auth) {
        return Money.of(cents, auth.currency());
    }

    private static ClearingResponse stateOf(AuthorizationRecord auth, UUID id, long amountMinor) {
        return new ClearingResponse(id, auth.id(), amountMinor, auth.status(),
                auth.heldMinor(), auth.capturedMinor(), auth.refundedMinor());
    }

    private void publish(String kind, ClearingResponse result) {
        authorizations.findView(result.authorizationId()).ifPresent(view -> events.publishAfterCommit(kind, new SwipeEvent(
                kind, view.id(), view.networkAuthId(), view.cardId(), view.cardLast4(), view.cardholderName(),
                view.companyId(), view.merchantName(), view.mcc(), result.amountMinor(), view.currency(),
                view.approved(), view.declineReason(), result.status(), view.decisionMs(),
                null, OffsetDateTime.now())));
    }
}
