package com.cardauth.engine.authorization;

import com.cardauth.engine.error.ApiException;
import com.cardauth.engine.events.LiveEvents;
import com.cardauth.engine.money.Money;
import com.cardauth.engine.risk.RiskAlertRepository;
import java.util.ArrayList;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

/**
 * Tells a true retry from a payment id reused for something else.
 *
 * <p>A saved answer may only be repeated for the payment it was given for. Every place that
 * finds an earlier answer by id must call {@link #requireSamePayment} before returning it.
 * Call it outside any transaction: it saves the alert and then throws, and a rollback would
 * lose the alert.
 */
@Component
public class ReusedPaymentIds {

    /** What didn't happen, shown to the operator. */
    public enum Refused {
        /** The merchant was told no. Nothing to clean up. */
        PAYMENT("payment_refused"),
        /** The network already said yes to the merchant, so a person has to sort it out. */
        ADVICE("advice_not_recorded");

        private final String action;

        Refused(String action) {
            this.action = action;
        }
    }

    private static final Logger log = LoggerFactory.getLogger(ReusedPaymentIds.class);

    private final RiskAlertRepository alerts;
    private final LiveEvents events;

    public ReusedPaymentIds(RiskAlertRepository alerts, LiveEvents events) {
        this.alerts = alerts;
        this.events = events;
    }

    /** Does nothing for a true retry. Otherwise raises an alert and throws 409. */
    public void requireSamePayment(AuthorizationRequest original, AuthorizationRequest repeat, Refused refused) {
        if (original.equals(repeat)) { // records: compares every field
            return;
        }
        log.warn("Payment id {} reused for a different payment ({}): first {}, now {}",
                original.networkAuthId(), refused.action, original, repeat);
        // Filed under the original payment's card: that one surely exists, and owns the id
        alerts.insertReusedId(original.networkAuthId(), original.cardId(), repeat.merchant().name(),
                        describe(original, repeat), refused.action)
                .flatMap(alerts::find)
                .ifPresent(alert -> events.publish("risk_alert", alert));
        // Says nothing about the original: the caller may not be allowed to see it
        throw new ApiException(HttpStatus.CONFLICT, "network_id_reused",
                repeat.networkAuthId() + " was already used for a different payment");
    }

    private static String describe(AuthorizationRequest original, AuthorizationRequest repeat) {
        List<String> different = new ArrayList<>();
        if (!original.cardId().equals(repeat.cardId())) {
            different.add("card");
        }
        if (original.amountMinor() != repeat.amountMinor()) {
            different.add("amount");
        }
        if (!original.currency().equals(repeat.currency())) {
            different.add("currency");
        }
        if (!original.merchant().equals(repeat.merchant())) {
            different.add("merchant");
        }
        return "First used for " + amount(original) + " at " + original.merchant().name()
                + "; sent again for " + amount(repeat) + " at " + repeat.merchant().name()
                + ". Different: " + String.join(", ", different) + ".";
    }

    private static String amount(AuthorizationRequest r) {
        try {
            return Money.of(r.amountMinor(), r.currency()).toString();
        } catch (IllegalArgumentException notARealCurrency) { // e.g. "ZZZ": declined, but still stored
            return r.currency() + " " + r.amountMinor() + " (minor units)";
        }
    }
}
