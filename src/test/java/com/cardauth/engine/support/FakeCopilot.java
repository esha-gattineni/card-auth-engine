package com.cardauth.engine.support;

import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * A stand-in for the LLM orchestration router: answers each path with whatever the test set,
 * and remembers the last body it received. Started once per test run.
 */
public final class FakeCopilot {

    private static final HttpServer SERVER;
    private static final Map<String, Reply> REPLIES = new ConcurrentHashMap<>();
    private static final Map<String, String> RECEIVED = new ConcurrentHashMap<>();

    record Reply(int status, String body) {
    }

    static {
        try {
            SERVER = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
        SERVER.createContext("/", exchange -> {
            String path = exchange.getRequestURI().getPath();
            RECEIVED.put(path, new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            RECEIVED.put(path + "#auth", String.valueOf(exchange.getRequestHeaders().getFirst("Authorization")));
            Reply reply = REPLIES.getOrDefault(path, new Reply(404, "{\"detail\":\"Not Found\"}"));
            byte[] bytes = reply.body().getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(reply.status(), bytes.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(bytes);
            }
        });
        SERVER.start();
    }

    private FakeCopilot() {
    }

    public static String url() {
        return "http://127.0.0.1:" + SERVER.getAddress().getPort();
    }

    public static void reply(String path, int status, String body) {
        REPLIES.put(path, new Reply(status, body));
    }

    public static String received(String path) {
        return RECEIVED.get(path);
    }

    /** The routing and usage block every router answer carries. */
    public static String meta(String model) {
        return """
                "request_id": "req_1", "model_used": "%s", "fallback_used": false,
                "routing": {"model_selected": "%s", "complexity_score": 0.12, "estimated_tokens": 40,
                            "estimated_output_tokens": 256, "estimated_cost_usd": 0.0001,
                            "latency_budget_ms": 8000, "reason": "Complexity 0.12 < threshold 0.65 → claude"},
                "usage": {"latency_ms": 420.5, "cost_usd": 0.00021, "usage_available": true}
                """.formatted(model, model);
    }
}
