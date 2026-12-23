package com.cardauth.engine.company;

import com.cardauth.engine.company.CompanyService.CompanySummary;
import com.cardauth.engine.idempotency.IdempotencyService;
import com.cardauth.engine.ledger.Balances;
import com.cardauth.engine.security.Caller;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.NotBlank;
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
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/** JSON uses snake_case (see application.yml), e.g. {@code amount_minor}. */
@RestController
@RequestMapping("/companies")
public class CompanyController {

    /** Largest single top-up: $10,000,000.00. Stops typos like an extra five zeros. */
    static final long MAX_FUNDING_MINOR = 1_000_000_000L;

    private final CompanyService companies;
    private final IdempotencyService idempotency;

    public CompanyController(CompanyService companies, IdempotencyService idempotency) {
        this.companies = companies;
        this.idempotency = idempotency;
    }

    public record CreateCompanyRequest(@NotBlank @Size(max = 200) String name) {
    }

    public record FundRequest(@Positive @Max(MAX_FUNDING_MINOR) long amountMinor) {
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    public Company create(@Valid @RequestBody CreateCompanyRequest request) {
        return companies.create(request.name());
    }

    @GetMapping
    public List<CompanySummary> list() {
        Caller caller = Caller.current();
        return companies.list().stream().filter(c -> caller.maySee(c.id())).toList();
    }

    /**
     * Top up. Send an {@code Idempotency-Key} header to make retries safe: the same key
     * returns the same response and moves the money only once.
     */
    @PostMapping("/{id}/fund")
    public Object fund(@PathVariable UUID id,
                       @Valid @RequestBody FundRequest request,
                       @RequestHeader(name = "Idempotency-Key", required = false) String idempotencyKey) {
        if (idempotencyKey == null || idempotencyKey.isBlank()) {
            return companies.fund(id, request.amountMinor());
        }
        return idempotency.execute(
                "fund:" + id + ":" + idempotencyKey.strip(),
                id + ":" + request.amountMinor(),
                () -> companies.fund(id, request.amountMinor()));
    }

    @GetMapping("/{id}/balance")
    public Balances balance(@PathVariable UUID id) {
        return companies.balance(id);
    }
}
