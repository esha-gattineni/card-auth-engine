package com.cardauth.engine.card;

import com.cardauth.engine.error.ApiException;
import com.cardauth.engine.error.NotFoundException;
import com.cardauth.engine.ledger.LedgerService;
import java.security.SecureRandom;
import java.util.List;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class CardService {

    private static final SecureRandom RANDOM = new SecureRandom();

    private final CardRepository cards;
    private final LedgerService ledger;

    public CardService(CardRepository cards, LedgerService ledger) {
        this.cards = cards;
        this.ledger = ledger;
    }

    /** Issues a card. If {@code last4} is null, random digits are picked (we never store full card numbers). */
    @Transactional
    public Card create(UUID companyId, String cardholderName, String last4) {
        ledger.companyAccounts(companyId).orElseThrow(() -> new NotFoundException("company", companyId));
        String digits = last4 != null ? last4 : String.format("%04d", RANDOM.nextInt(10_000));
        UUID id = cards.insert(companyId, cardholderName.strip(), digits);
        return get(id);
    }

    @Transactional(readOnly = true)
    public Card get(UUID id) {
        return cards.find(id).orElseThrow(() -> new NotFoundException("card", id));
    }

    @Transactional(readOnly = true)
    public List<Card> listForCompany(UUID companyId) {
        ledger.companyAccounts(companyId).orElseThrow(() -> new NotFoundException("company", companyId));
        return cards.findByCompany(companyId);
    }

    /**
     * Freeze, unfreeze or close a card. Closing is permanent.
     * The row lock means a status change and a swipe on the same card never interleave.
     */
    @Transactional
    public Card changeStatus(UUID id, CardStatus newStatus) {
        CardStatus current = cards.lockStatus(id).orElseThrow(() -> new NotFoundException("card", id));
        if (current == CardStatus.CLOSED && newStatus != CardStatus.CLOSED) {
            throw new ApiException(HttpStatus.CONFLICT, "card_closed", "A closed card can't be reopened");
        }
        cards.updateStatus(id, newStatus);
        return get(id);
    }

    /** Replaces the live rules. Every change is a new numbered version; old versions are kept. */
    @Transactional
    public Card setControls(UUID id, CardControls controls) {
        return setControls(id, controls, null);
    }

    @Transactional
    public Card setControls(UUID id, CardControls controls, String note) {
        cards.lockStatus(id).orElseThrow(() -> new NotFoundException("card", id));
        int version = cards.nextVersion(id);
        cards.insertVersion(id, version, "live", controls, note);
        cards.updateControls(id, controls, version);
        return get(id);
    }

    // ---- shadow mode: try a draft on live traffic before it can decline anyone ----

    /** Starts (or replaces) a shadow draft. Live decisions don't change. */
    @Transactional
    public Card startShadow(UUID id, CardControls draft, String note) {
        cards.lockStatus(id).orElseThrow(() -> new NotFoundException("card", id));
        int version = cards.nextVersion(id);
        cards.insertVersion(id, version, "shadow", draft, note);
        cards.setShadow(id, draft, version);
        return get(id);
    }

    @Transactional
    public Card stopShadow(UUID id) {
        cards.lockStatus(id).orElseThrow(() -> new NotFoundException("card", id));
        cards.setShadow(id, null, null);
        return get(id);
    }

    /** Makes the shadow draft the live rules, as a new version. */
    @Transactional
    public Card promoteShadow(UUID id) {
        cards.lockStatus(id).orElseThrow(() -> new NotFoundException("card", id));
        ShadowRules shadow = get(id).shadow();
        if (shadow == null) {
            throw new ApiException(HttpStatus.CONFLICT, "no_shadow_rules", "This card has no rules running in shadow");
        }
        cards.setShadow(id, null, null);
        return setControls(id, shadow.controls(), "Promoted from shadow version " + shadow.version());
    }

    @Transactional(readOnly = true)
    public List<ControlsVersion> versions(UUID id) {
        get(id);
        return cards.versions(id);
    }

    /** Puts an earlier version's rules back, as a new version. */
    @Transactional
    public Card rollback(UUID id, int version) {
        get(id);
        ControlsVersion old = cards.version(id, version)
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "rules_version_not_found",
                        "Card " + id + " has no rules version " + version));
        return setControls(id, old.controls(), "Rolled back to version " + version);
    }
}
