package com.cardauth.engine.rules;

import com.cardauth.engine.card.Card;
import com.cardauth.engine.card.CardControls;
import com.cardauth.engine.card.CardService;
import com.cardauth.engine.card.ControlsVersion;
import com.cardauth.engine.rules.Backtester.Report;
import com.cardauth.engine.rules.RuleLabService.ShadowReport;
import jakarta.validation.constraints.Size;
import java.util.List;
import java.util.UUID;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** Rule versions, shadow mode and backtests. See docs/risk-rules.md. */
@RestController
public class RuleLabController {

    private final CardService cards;
    private final RuleLabService lab;

    public RuleLabController(CardService cards, RuleLabService lab) {
        this.cards = cards;
        this.lab = lab;
    }

    public record BacktestRequest(CardControls controls, Integer days) {
    }

    /** "If these rules had been live for the last N days, what would have changed?" Changes nothing. */
    @PostMapping("/cards/{id}/backtest")
    public Report backtest(@PathVariable UUID id, @RequestBody BacktestRequest request) {
        return lab.backtest(id, request.controls(), request.days());
    }

    /** Runs a draft on every live swipe without letting it decide. Replaces any running draft. */
    @PutMapping("/cards/{id}/shadow-controls")
    public Card startShadow(@PathVariable UUID id, @RequestBody CardControls draft,
                            @RequestParam(required = false) @Size(max = 200) String note) {
        return cards.startShadow(id, draft, note);
    }

    @DeleteMapping("/cards/{id}/shadow-controls")
    public Card stopShadow(@PathVariable UUID id) {
        return cards.stopShadow(id);
    }

    @GetMapping("/cards/{id}/shadow-report")
    public ShadowReport shadowReport(@PathVariable UUID id) {
        return lab.shadowReport(id);
    }

    /** Makes the shadow draft live, as a new version. */
    @PostMapping("/cards/{id}/shadow-controls/promote")
    public Card promote(@PathVariable UUID id) {
        return cards.promoteShadow(id);
    }

    @GetMapping("/cards/{id}/controls/versions")
    public List<ControlsVersion> versions(@PathVariable UUID id) {
        return cards.versions(id);
    }

    @PostMapping("/cards/{id}/controls/versions/{version}/rollback")
    public Card rollback(@PathVariable UUID id, @PathVariable int version) {
        return cards.rollback(id, version);
    }
}
