package com.cardauth.engine.reconciliation;

import com.cardauth.engine.error.NotFoundException;
import java.util.List;
import java.util.UUID;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * The only addresses the AI investigator's key opens (see SecurityConfig). All of them read, none
 * of them write, so even an AI that has been tricked can't move money or close a case.
 */
@RestController
@RequestMapping("/evidence")
public class EvidenceController {

    private final EvidenceRepository evidence;

    public EvidenceController(EvidenceRepository evidence) {
        this.evidence = evidence;
    }

    @GetMapping("/discrepancies/{id}")
    public EvidenceRepository.Case discrepancy(@PathVariable UUID id) {
        return evidence.discrepancy(id).orElseThrow(() -> new NotFoundException("discrepancy", id));
    }

    /** Payments and network records for the same amount that are missing their other half. */
    @GetMapping("/discrepancies/{id}/similar")
    public List<Object> similar(@PathVariable UUID id) {
        return evidence.similar(id);
    }

    /** What we approved, charged and refunded. Empty if we never saw this payment id. */
    @GetMapping("/payment")
    public List<Object> payment(@RequestParam("network_auth_id") String networkAuthId) {
        return evidence.payment(networkAuthId);
    }

    /** Everything the network ever sent for a payment id or a clearing id. */
    @GetMapping("/network-records")
    public List<EvidenceRepository.NetworkRecord> networkRecords(@RequestParam String id) {
        return evidence.networkRecords(id);
    }

    @GetMapping("/ledger")
    public List<EvidenceRepository.LedgerMove> ledger(@RequestParam("network_auth_id") String networkAuthId) {
        return evidence.ledger(networkAuthId);
    }
}
