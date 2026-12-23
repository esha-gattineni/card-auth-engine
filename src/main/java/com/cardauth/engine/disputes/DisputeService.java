package com.cardauth.engine.disputes;

import com.cardauth.engine.authorization.AuthorizationRepository;
import com.cardauth.engine.authorization.AuthorizationRepository.AuthorizationRecord;
import com.cardauth.engine.card.CardService;
import com.cardauth.engine.card.CardStatus;
import com.cardauth.engine.config.AppProperties;
import com.cardauth.engine.disputes.DisputeRepository.DisputableCharge;
import com.cardauth.engine.error.ApiException;
import com.cardauth.engine.error.NotFoundException;
import com.cardauth.engine.events.LiveEvents;
import com.cardauth.engine.ledger.CompanyAccounts;
import com.cardauth.engine.ledger.LedgerService;
import com.cardauth.engine.ledger.MoneyMovements;
import com.cardauth.engine.money.Money;
import java.util.List;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Disputed charges (chargebacks). See docs/banking.md.
 *
 * <p>The company gets a temporary credit straight away. The merchant then has a deadline to
 * answer; silence means the company wins. If the merchant answers, the network decides.
 * Won: the merchant pays the money back. Lost: the temporary credit is taken back.
 *
 * <p>Opening a dispute locks the charge first, the same lock a refund takes, so the same money
 * can't be both refunded and disputed.
 */
@Service
public class DisputeService {

    private static final Logger log = LoggerFactory.getLogger(DisputeService.class);
    private static final int BATCH_SIZE = 100;

    /** Card networks usually stop accepting disputes about 120 days after the charge. */
    static final int MAX_AGE_DAYS = 120;

    private final DisputeRepository disputes;
    private final AuthorizationRepository authorizations;
    private final CardService cards;
    private final LedgerService ledger;
    private final LiveEvents events;
    private final AppProperties properties;
    private final TransactionTemplate tx;

    public DisputeService(DisputeRepository disputes, AuthorizationRepository authorizations, CardService cards,
                          LedgerService ledger, LiveEvents events, AppProperties properties, TransactionTemplate tx) {
        this.disputes = disputes;
        this.authorizations = authorizations;
        this.cards = cards;
        this.ledger = ledger;
        this.events = events;
        this.properties = properties;
        this.tx = tx;
    }

    /** @param amountMinor null to dispute everything that's left of the charge */
    @Transactional
    public Dispute open(UUID authorizationId, Long amountMinor, String reason, String note) {
        AuthorizationRecord charge = authorizations.lockAuthorization(authorizationId)
                .orElseThrow(() -> new NotFoundException("authorization", authorizationId));
        if (charge.capturedMinor() == 0) {
            throw new ApiException(HttpStatus.CONFLICT, "nothing_charged",
                    "Nothing was charged on this swipe yet, so there's nothing to dispute");
        }
        if (disputes.olderThan(authorizationId, MAX_AGE_DAYS)) {
            throw new ApiException(HttpStatus.UNPROCESSABLE_ENTITY, "dispute_too_late",
                    "Charges can be disputed for " + MAX_AGE_DAYS + " days");
        }
        long left = charge.capturedMinor() - charge.refundedMinor() - disputes.disputedEver(authorizationId);
        long amount = amountMinor == null ? left : amountMinor;
        if (left <= 0 || amount > left) {
            throw new ApiException(HttpStatus.UNPROCESSABLE_ENTITY, "dispute_exceeds_charge",
                    left <= 0 ? "This charge was already fully refunded or disputed"
                            : "Only " + Money.of(left, charge.currency()) + " of this charge can still be disputed");
        }

        UUID id = disputes.insert(authorizationId, charge.companyId(), amount, reason,
                note == null || note.isBlank() ? null : note.strip(), properties.banking().disputeResponseDays());
        CompanyAccounts company = accounts(charge.companyId());
        if (reason.equals("fraud") && cards.get(charge.cardId()).status() == CardStatus.ACTIVE) {
            cards.changeStatus(charge.cardId(), CardStatus.FROZEN); // someone else has the card number
        }
        ledger.post(MoneyMovements.disputeCredit(company, ledger.disputeCredits(),
                Money.of(amount, charge.currency()), id));
        return publish(id);
    }

    /** The merchant argues back. */
    @Transactional
    public Dispute submitEvidence(UUID id, String evidence) {
        Dispute dispute = lockOpen(id);
        if (!dispute.status().equals("waiting_for_merchant")) {
            throw new ApiException(HttpStatus.CONFLICT, "evidence_already_sent", "The merchant already answered");
        }
        disputes.saveEvidence(id, evidence.strip());
        return publish(id);
    }

    /** The network's final answer. */
    @Transactional
    public Dispute decide(UUID id, boolean companyWins) {
        Dispute dispute = lockOpen(id);
        if (companyWins) {
            win(dispute, "The network ruled for the cardholder");
        } else {
            lose(dispute);
        }
        return publish(id);
    }

    private void win(Dispute dispute, String why) {
        CompanyAccounts company = accounts(dispute.companyId());
        ledger.post(MoneyMovements.disputeWon(company, ledger.networkSettlement(), ledger.disputeCredits(),
                Money.of(dispute.amountMinor(), company.currency()), dispute.id()));
        disputes.resolve(dispute.id(), "won", why, 0);
    }

    /**
     * Takes the temporary credit back. If the company already spent it, takes what's there and
     * leaves the rest as the bank's loss, so a balance never goes below zero.
     */
    private void lose(Dispute dispute) {
        CompanyAccounts company = accounts(dispute.companyId());
        long takeBack = Math.min(ledger.lockAvailableBalance(dispute.companyId()), dispute.amountMinor());
        if (takeBack > 0) {
            ledger.post(MoneyMovements.disputeLost(company, ledger.disputeCredits(),
                    Money.of(takeBack, company.currency()), dispute.id()));
        }
        disputes.resolve(dispute.id(), "lost", "The network ruled for the merchant",
                dispute.amountMinor() - takeBack);
    }

    // ---- deadline ------------------------------------------------------------

    @Scheduled(initialDelayString = "PT30S", fixedDelayString = "PT1M")
    void run() {
        int closed = closePastDeadline();
        if (closed > 0) {
            log.info("Closed {} disputes the merchant never answered", closed);
        }
    }

    /** Merchants that never answered lose. @return how many disputes were closed */
    public int closePastDeadline() {
        int closed = 0;
        for (UUID id : disputes.pastDeadline(BATCH_SIZE)) {
            try {
                closed += tx.execute(s -> {
                    Dispute dispute = disputes.lock(id).orElseThrow();
                    if (!dispute.status().equals("waiting_for_merchant")) {
                        return 0; // answered or decided while we waited for the lock
                    }
                    win(dispute, "The merchant didn't answer in time");
                    publish(id);
                    return 1;
                });
            } catch (RuntimeException e) {
                log.error("Couldn't close dispute {}; it will be tried again", id, e);
            }
        }
        return closed;
    }

    // ---- reading ------------------------------------------------------------

    @Transactional(readOnly = true)
    public List<Dispute> list(UUID companyId, int limit) {
        accounts(companyId);
        return disputes.forCompany(companyId, limit);
    }

    @Transactional(readOnly = true)
    public List<DisputableCharge> disputable(UUID companyId, int limit) {
        accounts(companyId);
        return disputes.disputable(companyId, MAX_AGE_DAYS, limit);
    }

    @Transactional(readOnly = true)
    public Dispute get(UUID id) {
        return disputes.find(id).orElseThrow(() -> new NotFoundException("dispute", id));
    }

    private Dispute lockOpen(UUID id) {
        Dispute dispute = disputes.lock(id).orElseThrow(() -> new NotFoundException("dispute", id));
        if (!dispute.isOpen()) {
            throw new ApiException(HttpStatus.CONFLICT, "dispute_closed", "This dispute was already " + dispute.status());
        }
        return dispute;
    }

    private Dispute publish(UUID id) {
        Dispute dispute = disputes.find(id).orElseThrow();
        events.publishAfterCommit("dispute", dispute);
        return dispute;
    }

    private CompanyAccounts accounts(UUID companyId) {
        return ledger.companyAccounts(companyId).orElseThrow(() -> new NotFoundException("company", companyId));
    }
}
