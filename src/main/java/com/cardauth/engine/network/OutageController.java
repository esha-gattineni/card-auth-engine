package com.cardauth.engine.network;

import com.cardauth.engine.security.Caller;
import com.cardauth.engine.simulator.CardNetworkSimulator;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/** The outage demo: take the engine down, watch the network stand in, bring it back. */
@RestController
public class OutageController {

    private final CardNetworkGateway network;
    private final CardNetworkSimulator simulator;

    public OutageController(CardNetworkGateway network, CardNetworkSimulator simulator) {
        this.network = network;
        this.simulator = simulator;
    }

    public record EngineSwitch(boolean online) {
    }

    @GetMapping("/engine/status")
    public EngineStatus status() {
        EngineStatus status = network.status();
        return Caller.current().seesEveryCompany() ? status : status.withoutReport();
    }

    /**
     * {@code {"online": false}} takes the engine down. {@code {"online": true}} brings it back,
     * syncs every decision the network made meanwhile and returns the status with the
     * catch-up report in {@code last_reconciliation}.
     */
    @PutMapping("/engine/status")
    public EngineStatus change(@RequestBody EngineSwitch request) {
        if (request.online()) {
            simulator.bringEngineBack();
            return network.status();
        }
        return network.takeEngineDown();
    }
}
