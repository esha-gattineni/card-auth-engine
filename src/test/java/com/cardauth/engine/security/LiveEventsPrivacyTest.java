package com.cardauth.engine.security;

import static org.assertj.core.api.Assertions.assertThat;

import com.cardauth.engine.authorization.AuthorizationService;
import com.cardauth.engine.events.LiveEvents;
import com.cardauth.engine.network.CardNetworkGateway;
import com.cardauth.engine.support.PostgresTestBase;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;

/** The live stream over a real connection: a company only hears about itself. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
    "app.demo.enabled=true", "app.demo.seed-on-startup=true"})
class LiveEventsPrivacyTest extends PostgresTestBase {

    @LocalServerPort
    int port;

    @Autowired
    AccountService accounts;

    @Autowired
    AuthorizationService authorizations;

    @Autowired
    CardNetworkGateway network;

    @Autowired
    LiveEvents events;

    @Test
    void aCompanyHearsItsOwnPaymentsAndTheBankHearsAll() throws Exception {
        UUID mine = newCompany(10_000);
        UUID myCard = newCard(mine, null).id();
        UUID theirCard = newCard(newCompany(10_000), null).id();
        String email = UUID.randomUUID() + "@test.local";
        accounts.createUser(email, "Finance", "correct horse battery", mine);

        try (HttpClient http = HttpClient.newHttpClient()) {
            List<String> finance = listen(http, accounts.login(email, "correct horse battery").token());
            List<String> bank = listen(http, accounts.loginWithoutPassword("admin@demo.local").token());
            waitFor(finance, "connected");
            waitFor(bank, "connected");

            var theirSwipe = swipe(theirCard, 1_000, "5812");
            authorizations.authorize(theirSwipe);
            authorizations.authorize(theirSwipe); // a duplicate has its own event
            authorizations.authorize(swipe(myCard, 2_000, "5812"));
            network.takeEngineDown();
            network.bringEngineBack();
            waitFor(finance, "\"online\":true");
            waitFor(bank, "\"online\":true");

            assertThat(String.join("\n", bank)).contains(theirCard.toString(), myCard.toString(), "event:duplicate");
            assertThat(String.join("\n", finance)).contains(myCard.toString())
                    .doesNotContain(theirCard.toString(), "event:duplicate", "last_reconciliation", "event:reconciliation");
            http.shutdownNow();
        }
    }

    private List<String> listen(HttpClient http, String token) {
        List<String> lines = new CopyOnWriteArrayList<>();
        HttpRequest request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/events"))
                .header("Authorization", "Bearer " + token).build();
        http.sendAsync(request, HttpResponse.BodyHandlers.fromLineSubscriber(new java.util.concurrent.Flow.Subscriber<>() {
            @Override
            public void onSubscribe(java.util.concurrent.Flow.Subscription s) {
                s.request(Long.MAX_VALUE);
            }

            @Override
            public void onNext(String line) {
                lines.add(line);
            }

            @Override
            public void onError(Throwable t) {
            }

            @Override
            public void onComplete() {
            }
        }));
        return lines;
    }

    private static void waitFor(List<String> lines, String text) throws InterruptedException {
        for (int i = 0; i < 100 && lines.stream().noneMatch(l -> l.contains(text)); i++) {
            Thread.sleep(50);
        }
        assertThat(String.join("\n", lines)).contains(text);
    }
}
