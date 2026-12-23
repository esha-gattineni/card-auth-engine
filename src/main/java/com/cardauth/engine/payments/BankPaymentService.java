package com.cardauth.engine.payments;

import com.cardauth.engine.config.AppProperties;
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
 * Paying suppliers by bank transfer. See docs/banking.md.
 *
 * <p>A small payment goes straight out. A big one waits until a second person approves it,
 * and no money moves before that. Once sent, the money is "in transit" until the bank either
 * confirms it or sends it back.
 *
 * <p>Every step locks the payment row first and then accounts in the ledger's fixed order.
 */
@Service
public class BankPaymentService {

    private static final Logger log = LoggerFactory.getLogger(BankPaymentService.class);
    private static final int BATCH_SIZE = 100;

    /** Test accounts ending in these digits don't exist at the simulated bank, so payments bounce. */
    static final String CLOSED_ACCOUNT_LAST4 = "0000";
    /** The US bank network's code for "no such account". */
    static final String NO_ACCOUNT = "R03";

    private final BankPaymentRepository payments;
    private final LedgerService ledger;
    private final LiveEvents events;
    private final AppProperties.Banking settings;
    private final TransactionTemplate tx;

    public BankPaymentService(BankPaymentRepository payments, LedgerService ledger, LiveEvents events,
                              AppProperties properties, TransactionTemplate tx) {
        this.payments = payments;
        this.ledger = ledger;
        this.events = events;
        this.settings = properties.banking();
        this.tx = tx;
    }

    // ---- payees -----------------------------------------------------------

    @Transactional
    public Payee addPayee(UUID companyId, String name, String routingNumber, String accountNumber) {
        accounts(companyId);
        if (!RoutingNumber.isValid(routingNumber)) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "invalid_routing_number",
                    "That routing number fails its checksum, so a digit is probably mistyped");
        }
        return payments.insertPayee(companyId, name.strip(), routingNumber,
                accountNumber.substring(accountNumber.length() - 4));
    }

    @Transactional(readOnly = true)
    public List<Payee> payees(UUID companyId) {
        accounts(companyId);
        return payments.payees(companyId);
    }

    // ---- create, approve, reject --------------------------------------------

    /**
     * Creates a payment. It needs a second person if everything sent to this payee in the last
     * 24 hours, plus this, is over the threshold. So one big payment can't be split into small ones.
     */
    @Transactional
    public BankPayment create(UUID companyId, UUID payeeId, long amountMinor, String memo, String createdBy) {
        accounts(companyId);
        Payee payee = payments.lockPayee(payeeId)
                .filter(p -> p.companyId().equals(companyId))
                .orElseThrow(() -> new NotFoundException("payee", payeeId));
        boolean needsApproval =
                Math.addExact(payments.sentInLastDay(payee.id()), amountMinor) > settings.approvalAboveMinor();
        String note = memo == null || memo.isBlank() ? null : memo.strip();
        UUID id = payments.insert(companyId, payeeId, amountMinor, note, needsApproval, createdBy.strip());
        if (!needsApproval) {
            send(payments.lock(id).orElseThrow(), null);
        }
        return publish(id);
    }

    /** A second person says yes, and the money goes out. */
    @Transactional
    public BankPayment approve(UUID id, String approver) {
        BankPayment payment = lockPending(id);
        if (payment.createdBy().equalsIgnoreCase(approver.strip())) {
            throw new ApiException(HttpStatus.FORBIDDEN, "same_person",
                    payment.createdBy() + " created this payment, so someone else has to approve it");
        }
        send(payment, approver.strip());
        return publish(id);
    }

    @Transactional
    public BankPayment reject(UUID id, String by) {
        lockPending(id);
        payments.markRejected(id, by.strip());
        return publish(id);
    }

    private BankPayment lockPending(UUID id) {
        BankPayment payment = payments.lock(id).orElseThrow(() -> new NotFoundException("payment", id));
        if (!payment.status().equals("pending_approval")) {
            throw new ApiException(HttpStatus.CONFLICT, "payment_not_pending",
                    "This payment was already " + (payment.status().equals("rejected") ? "rejected" : "approved"));
        }
        return payment;
    }

    /** Fails with insufficient_funds, changing nothing, if the company can't cover it. */
    private void send(BankPayment payment, String approver) {
        CompanyAccounts company = accounts(payment.companyId());
        ledger.post(MoneyMovements.payment(company, ledger.paymentsInTransit(), money(payment, company), payment.id()));
        payments.markProcessing(payment.id(), approver, settings.settleSeconds());
    }

    // ---- what the bank does next ----------------------------------------------

    @Scheduled(initialDelay = 10_000, fixedDelay = 2_000)
    void run() {
        settleDue();
    }

    /**
     * The simulated bank answers every payment that has been in transit long enough.
     * Each one is its own transaction and is re-checked under a lock, so running this on
     * several servers at once is safe.
     *
     * @return how many payments were settled or returned
     */
    public int settleDue() {
        int done = 0;
        for (UUID id : payments.due(BATCH_SIZE)) {
            try {
                Boolean changed = tx.execute(s -> settle(id));
                done += Boolean.TRUE.equals(changed) ? 1 : 0;
            } catch (RuntimeException e) {
                log.error("Couldn't settle bank payment {}; it will be tried again", id, e);
            }
        }
        return done;
    }

    private boolean settle(UUID id) {
        BankPayment payment = payments.lock(id).orElseThrow();
        if (!payment.status().equals("processing")) {
            return false; // another server got here first
        }
        if (payment.payeeAccountLast4().equals(CLOSED_ACCOUNT_LAST4)) {
            sendBack(payment, NO_ACCOUNT);
        } else {
            CompanyAccounts company = accounts(payment.companyId());
            ledger.post(MoneyMovements.paymentSettled(company, ledger.paymentsInTransit(), ledger.externalBank(),
                    money(payment, company), id));
            payments.markSettled(id);
        }
        publish(id);
        return true;
    }

    /**
     * The supplier's bank returns a payment. This can happen even after it settled.
     * Safe to repeat: the money comes back once.
     */
    @Transactional
    public BankPayment returnPayment(UUID id, String code) {
        BankPayment payment = payments.lock(id).orElseThrow(() -> new NotFoundException("payment", id));
        if (payment.status().equals("returned")) {
            return payment;
        }
        if (!payment.status().equals("processing") && !payment.status().equals("settled")) {
            throw new ApiException(HttpStatus.CONFLICT, "payment_not_sent", "This payment was never sent to the bank");
        }
        sendBack(payment, code);
        return publish(id);
    }

    private void sendBack(BankPayment payment, String code) {
        CompanyAccounts company = accounts(payment.companyId());
        UUID from = payment.status().equals("settled") ? ledger.externalBank() : ledger.paymentsInTransit();
        ledger.post(MoneyMovements.paymentReturned(company, from, money(payment, company), payment.id()));
        payments.markReturned(payment.id(), code);
    }

    // ---- reading ------------------------------------------------------------

    @Transactional(readOnly = true)
    public List<BankPayment> list(UUID companyId, int limit) {
        accounts(companyId);
        return payments.forCompany(companyId, limit);
    }

    @Transactional(readOnly = true)
    public BankPayment get(UUID id) {
        return payments.find(id).orElseThrow(() -> new NotFoundException("payment", id));
    }

    public long approvalAboveMinor() {
        return settings.approvalAboveMinor();
    }

    private BankPayment publish(UUID id) {
        BankPayment payment = payments.find(id).orElseThrow();
        events.publishAfterCommit("bank_payment", payment);
        return payment;
    }

    private CompanyAccounts accounts(UUID companyId) {
        return ledger.companyAccounts(companyId).orElseThrow(() -> new NotFoundException("company", companyId));
    }

    private static Money money(BankPayment payment, CompanyAccounts company) {
        return Money.of(payment.amountMinor(), company.currency());
    }
}
