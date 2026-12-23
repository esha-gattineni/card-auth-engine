package com.cardauth.engine.disputes;

import com.cardauth.engine.disputes.DisputeRepository.DisputableCharge;
import jakarta.validation.Valid;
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
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class DisputeController {

    private final DisputeService disputes;

    public DisputeController(DisputeService disputes) {
        this.disputes = disputes;
    }

    /** Leave out {@code amount_minor} to dispute the whole charge. */
    public record NewDispute(
            @Positive Long amountMinor,
            @NotNull @Pattern(regexp = "fraud|duplicate|not_received|not_as_described|wrong_amount",
                    message = "must be fraud, duplicate, not_received, not_as_described or wrong_amount") String reason,
            @Size(max = 1000) String note) {
    }

    public record Evidence(@NotBlank @Size(max = 2000) String evidence) {
    }

    /** {@code outcome} is from the company's side. */
    public record Ruling(@NotNull @Pattern(regexp = "won|lost", message = "must be won or lost") String outcome) {
    }

    @PostMapping("/authorizations/{id}/disputes")
    @ResponseStatus(HttpStatus.CREATED)
    public Dispute open(@PathVariable UUID id, @Valid @RequestBody NewDispute request) {
        return disputes.open(id, request.amountMinor(), request.reason(), request.note());
    }

    /** Open disputes first, then newest first. */
    @GetMapping("/companies/{id}/disputes")
    public List<Dispute> list(@PathVariable UUID id, @RequestParam(defaultValue = "50") int limit) {
        return disputes.list(id, Math.clamp(limit, 1, 500));
    }

    @GetMapping("/companies/{id}/disputable-charges")
    public List<DisputableCharge> disputable(@PathVariable UUID id, @RequestParam(defaultValue = "20") int limit) {
        return disputes.disputable(id, Math.clamp(limit, 1, 200));
    }

    @GetMapping("/disputes/{id}")
    public Dispute get(@PathVariable UUID id) {
        return disputes.get(id);
    }

    /** Called by the network with the merchant's answer. */
    @PostMapping("/network/disputes/{id}/evidence")
    public Dispute evidence(@PathVariable UUID id, @Valid @RequestBody Evidence request) {
        return disputes.submitEvidence(id, request.evidence());
    }

    /** Called by the network with its ruling. */
    @PostMapping("/network/disputes/{id}/decision")
    public Dispute decide(@PathVariable UUID id, @Valid @RequestBody Ruling request) {
        return disputes.decide(id, request.outcome().equals("won"));
    }
}
