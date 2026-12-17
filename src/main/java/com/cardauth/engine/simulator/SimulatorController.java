package com.cardauth.engine.simulator;

import com.cardauth.engine.simulator.CardNetworkSimulator.DoubleSwipeResult;
import com.cardauth.engine.simulator.CardNetworkSimulator.SimulatedSwipe;
import com.cardauth.engine.simulator.CardNetworkSimulator.StressResult;
import java.util.UUID;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** Demo controls for the fake card network. Used by the dashboard's buttons. */
@RestController
@RequestMapping("/simulator")
public class SimulatorController {

    private final CardNetworkSimulator simulator;
    private final CardTestingAttack attack;

    public SimulatorController(CardNetworkSimulator simulator, CardTestingAttack attack) {
        this.simulator = simulator;
        this.attack = attack;
    }

    /** Plays a card-testing attack: tiny swipes from a leaked batch of cards. See docs/risk-rules.md. */
    @PostMapping("/card-testing-attack")
    public CardTestingAttack.AttackResult cardTestingAttack() {
        return attack.run();
    }

    /** Body is optional; leave out card_id for a random card. */
    public record SwipeOptions(UUID cardId) {
    }

    public record StressOptions(Integer count, Integer concurrency) {
    }

    public record AutoTraffic(boolean enabled) {
    }

    @PostMapping("/swipes")
    public SimulatedSwipe swipe(@RequestBody(required = false) SwipeOptions options) {
        return simulator.swipe(options == null ? null : options.cardId());
    }

    @PostMapping("/double-swipes")
    public DoubleSwipeResult doubleSwipe(@RequestBody(required = false) SwipeOptions options) {
        return simulator.doubleSwipe(options == null ? null : options.cardId());
    }

    @PostMapping("/stress")
    public StressResult stress(@RequestBody(required = false) StressOptions options) {
        int count = options == null || options.count() == null ? 1000 : options.count();
        int concurrency = options == null || options.concurrency() == null ? 16 : options.concurrency();
        return simulator.stress(count, concurrency);
    }

    @GetMapping("/auto")
    public AutoTraffic autoTraffic() {
        return new AutoTraffic(simulator.isAutoTraffic());
    }

    @PutMapping("/auto")
    public AutoTraffic setAutoTraffic(@RequestBody AutoTraffic request) {
        simulator.setAutoTraffic(request.enabled());
        return new AutoTraffic(simulator.isAutoTraffic());
    }
}
