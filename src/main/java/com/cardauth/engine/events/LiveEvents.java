package com.cardauth.engine.events;

import com.cardauth.engine.security.Caller;
import com.cardauth.engine.security.CompanyOwned;
import java.io.IOException;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.springframework.http.MediaType;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/**
 * Pushes events (swipes, captures, refunds...) to every open dashboard over Server-Sent Events.
 *
 * <p>Sending happens on a separate thread, so a slow browser can never slow down a swipe
 * decision. Events are only published after the database transaction has committed.
 *
 * <p>Each dashboard only gets its own company's events. An event with no company goes to the
 * bank's staff only.
 */
@Component
public class LiveEvents {

    private record Listener(SseEmitter emitter, Caller caller) {
    }

    private final List<Listener> listeners = new CopyOnWriteArrayList<>();
    private final ExecutorService sender = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "live-events");
        t.setDaemon(true);
        return t;
    });

    public SseEmitter subscribe(Caller caller) {
        // Closes when the sign-in runs out; the browser reconnects, and then needs a valid one
        long timeout = caller.expiresAt() == null ? 0L
                : Math.max(1, Duration.between(OffsetDateTime.now(), caller.expiresAt()).toMillis());
        SseEmitter emitter = new SseEmitter(timeout);
        Listener listener = new Listener(emitter, caller);
        listeners.add(listener);
        emitter.onCompletion(() -> listeners.remove(listener));
        emitter.onTimeout(emitter::complete);
        emitter.onError(e -> listeners.remove(listener));
        sender.execute(() -> send(listener, "hello", Map.of("message", "connected")));
        return emitter;
    }

    /** Queue an event for every dashboard allowed to see it. Never blocks the caller. */
    public void publish(String type, Object payload) {
        publish(type, payload, null);
    }

    /** {@code forCompanies} is what everyone but the bank's staff gets; null = nothing. */
    public void publish(String type, Object payload, Object forCompanies) {
        if (listeners.isEmpty()) {
            return;
        }
        UUID owner = payload instanceof CompanyOwned owned ? owned.companyId() : null;
        sender.execute(() -> {
            for (Listener listener : listeners) {
                if (listener.caller().maySee(owner)) {
                    send(listener, type, payload);
                } else if (forCompanies != null) {
                    send(listener, type, forCompanies);
                }
            }
        });
    }

    /**
     * Publishes once the current database transaction commits (or right away if there
     * isn't one), so a dashboard never sees something that later rolled back.
     */
    public void publishAfterCommit(String type, Object payload) {
        if (!TransactionSynchronizationManager.isSynchronizationActive()) {
            publish(type, payload);
            return;
        }
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                publish(type, payload);
            }
        });
    }

    public int listenerCount() {
        return listeners.size();
    }

    /** Keeps idle connections open through proxies that close quiet connections. */
    @Scheduled(fixedRate = 15_000)
    void heartbeat() {
        if (listeners.isEmpty()) {
            return;
        }
        sender.execute(() -> {
            for (Listener listener : listeners) {
                try {
                    listener.emitter().send(SseEmitter.event().comment("ping"));
                } catch (IOException | IllegalStateException e) {
                    listeners.remove(listener);
                }
            }
        });
    }

    private void send(Listener listener, String type, Object payload) {
        try {
            listener.emitter().send(SseEmitter.event().name(type).data(payload, MediaType.APPLICATION_JSON));
        } catch (IOException | IllegalStateException e) {
            listeners.remove(listener); // browser went away
        }
    }
}
