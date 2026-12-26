package com.cardauth.engine.reconciliation;

import com.cardauth.engine.config.AppProperties;
import com.cardauth.engine.reconciliation.Investigation.Evidence;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

/** Calls the investigator service (the {@code investigator/} folder), which runs the AI agent. */
@Component
class InvestigatorClient {

    record Answer(String cause, String summary, List<Evidence> evidence, String recommendation,
                  String model, Integer inputTokens, Integer outputTokens) {
    }

    private final AppProperties.Investigator settings;
    private final RestClient http;

    InvestigatorClient(AppProperties properties, RestClient.Builder builder) {
        this.settings = properties.investigator();
        var factory = new JdkClientHttpRequestFactory(HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofSeconds(5)).build());
        factory.setReadTimeout(Duration.ofSeconds(settings.timeoutSeconds()));
        this.http = builder.requestFactory(factory).build();
    }

    /** Only the id is sent. The agent looks up the rest itself, with its read-only key. */
    Answer investigate(UUID discrepancyId) {
        return http.post().uri(settings.url() + "/investigate")
                .header("Authorization", "Bearer " + settings.key())
                .body(Map.of("discrepancy_id", discrepancyId))
                .retrieve()
                .body(Answer.class);
    }
}
