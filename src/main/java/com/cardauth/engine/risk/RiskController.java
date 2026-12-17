package com.cardauth.engine.risk;

import java.util.List;
import java.util.UUID;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class RiskController {

    private final RiskAlertRepository alerts;

    public RiskController(RiskAlertRepository alerts) {
        this.alerts = alerts;
    }

    /** Newest first. With company_id: that company's alerts plus merchant-wide ones. */
    @GetMapping("/risk/alerts")
    public List<RiskAlert> alerts(@RequestParam(name = "company_id", required = false) UUID companyId,
                                  @RequestParam(defaultValue = "50") int limit) {
        return alerts.recent(companyId, Math.max(1, Math.min(limit, 200)));
    }
}
