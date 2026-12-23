package com.cardauth.engine.events;

import com.cardauth.engine.security.Caller;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

@RestController
public class EventsController {

    private final LiveEvents events;

    public EventsController(LiveEvents events) {
        this.events = events;
    }

    /** Server-Sent Events: one event per decision, capture, reversal, refund and expiry. Only the caller's own company. */
    @GetMapping(path = "/events", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter stream() {
        return events.subscribe(Caller.current());
    }
}
