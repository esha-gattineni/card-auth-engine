package com.cardauth.engine.card;

import com.cardauth.engine.security.CompanyGuard;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import java.util.List;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class CardController {

    private final CardService cards;
    private final CompanyGuard guard;

    public CardController(CardService cards, CompanyGuard guard) {
        this.cards = cards;
        this.guard = guard;
    }

    public record CreateCardRequest(
            @NotNull UUID companyId,
            @NotBlank @Size(max = 100) String cardholderName,
            @Pattern(regexp = "\\d{4}", message = "must be 4 digits") String last4) {
    }

    /** {@code { "status": "frozen" }}. Accepts "active", "frozen" or "closed". */
    public record StatusRequest(@NotNull CardStatus status) {
    }

    @PostMapping("/cards")
    @ResponseStatus(HttpStatus.CREATED)
    public Card create(@Valid @RequestBody CreateCardRequest request) {
        guard.requireCompany(request.companyId());
        return cards.create(request.companyId(), request.cardholderName(), request.last4());
    }

    @GetMapping("/cards/{id}")
    public Card get(@PathVariable UUID id) {
        return cards.get(id);
    }

    @GetMapping("/companies/{companyId}/cards")
    public List<Card> listForCompany(@PathVariable UUID companyId) {
        return cards.listForCompany(companyId);
    }

    @PatchMapping("/cards/{id}")
    public Card changeStatus(@PathVariable UUID id, @Valid @RequestBody StatusRequest request) {
        return cards.changeStatus(id, request.status());
    }

    /** Replaces all of the card's rules. Send null (or leave out) a field to remove that rule. */
    @PutMapping("/cards/{id}/controls")
    public Card setControls(@PathVariable UUID id, @RequestBody CardControls controls) {
        return cards.setControls(id, controls);
    }
}
