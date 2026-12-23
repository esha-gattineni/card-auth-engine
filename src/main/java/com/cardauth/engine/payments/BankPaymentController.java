package com.cardauth.engine.payments;

import com.cardauth.engine.idempotency.IdempotencyService;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;
import java.util.List;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class BankPaymentController {

    /** Largest single payment: $10,000,000.00, the same cap as a top-up. */
    static final long MAX_PAYMENT_MINOR = 1_000_000_000L;

    private final BankPaymentService payments;
    private final IdempotencyService idempotency;

    public BankPaymentController(BankPaymentService payments, IdempotencyService idempotency) {
        this.payments = payments;
        this.idempotency = idempotency;
    }

    public record NewPayee(
            @NotBlank @Size(max = 100) String name,
            @NotBlank String routingNumber,
            @NotNull @Pattern(regexp = "[0-9]{4,17}", message = "must be 4 to 17 digits") String accountNumber) {
    }

    /** {@code created_by} is a plain name because the demo has no logins. */
    public record NewPayment(
            @NotNull UUID payeeId,
            @Positive @Max(MAX_PAYMENT_MINOR) long amountMinor,
            @Size(max = 140) String memo,
            @NotBlank @Size(max = 100) String createdBy) {
    }

    public record Decision(@NotBlank @Size(max = 100) String by) {
    }

    public record Return(@NotNull @Pattern(regexp = "R[0-9]{2}", message = "must look like R03") String code) {
    }

    public record PaymentsView(long approvalAboveMinor, List<BankPayment> payments) {
    }

    @PostMapping("/companies/{id}/payees")
    @ResponseStatus(HttpStatus.CREATED)
    public Payee addPayee(@PathVariable UUID id, @Valid @RequestBody NewPayee request) {
        return payments.addPayee(id, request.name(), request.routingNumber(), request.accountNumber());
    }

    @GetMapping("/companies/{id}/payees")
    public List<Payee> payees(@PathVariable UUID id) {
        return payments.payees(id);
    }

    /** Send an {@code Idempotency-Key} header so a retry can't pay the supplier twice. */
    @PostMapping("/companies/{id}/bank-payments")
    public Object create(@PathVariable UUID id, @Valid @RequestBody NewPayment request,
                         @RequestHeader(name = "Idempotency-Key", required = false) String idempotencyKey) {
        if (idempotencyKey == null || idempotencyKey.isBlank()) {
            return create(id, request);
        }
        return idempotency.execute("payment:" + id + ":" + idempotencyKey.strip(), id + ":" + request,
                () -> create(id, request));
    }

    private BankPayment create(UUID id, NewPayment r) {
        return payments.create(id, r.payeeId(), r.amountMinor(), r.memo(), r.createdBy());
    }

    /** Payments waiting for approval first, then newest first. */
    @GetMapping("/companies/{id}/bank-payments")
    public PaymentsView list(@PathVariable UUID id, @RequestParam(defaultValue = "50") int limit) {
        return new PaymentsView(payments.approvalAboveMinor(), payments.list(id, Math.clamp(limit, 1, 500)));
    }

    @GetMapping("/bank-payments/{id}")
    public BankPayment get(@PathVariable UUID id) {
        return payments.get(id);
    }

    @PostMapping("/bank-payments/{id}/approve")
    public BankPayment approve(@PathVariable UUID id, @Valid @RequestBody Decision decision) {
        return payments.approve(id, decision.by());
    }

    @PostMapping("/bank-payments/{id}/reject")
    public BankPayment reject(@PathVariable UUID id, @Valid @RequestBody Decision decision) {
        return payments.reject(id, decision.by());
    }

    /** Called by the bank when it sends a payment back. */
    @PostMapping("/network/bank-payments/{id}/returns")
    public BankPayment returned(@PathVariable UUID id, @Valid @RequestBody Return request) {
        return payments.returnPayment(id, request.code());
    }
}
