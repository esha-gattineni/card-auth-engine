package com.cardauth.engine.risk;

import com.cardauth.engine.security.Caller;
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
        Caller caller = Caller.current();
        int max = Math.clamp(limit, 1, 200);
        if (caller.seesEveryCompany()) {
            return alerts.recent(companyId, max);
        }
        // Merchant-wide alerts are shared, but not whose card set them off
        return alerts.recent(caller.companyId(), max).stream()
                .map(a -> a.companyId() == null ? a.withoutCard() : a).toList();
    }
}
