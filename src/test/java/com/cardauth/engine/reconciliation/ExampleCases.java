package com.cardauth.engine.reconciliation;

import com.cardauth.engine.authorization.AuthorizationRequest;
import com.cardauth.engine.authorization.AuthorizationResponse;
import com.cardauth.engine.authorization.AuthorizationService;
import com.cardauth.engine.authorization.ClearingService;
import com.cardauth.engine.card.Card;
import com.cardauth.engine.card.CardService;
import com.cardauth.engine.card.CardStatus;
import com.cardauth.engine.company.CompanyService;
import com.cardauth.engine.company.CompanyService.CompanySummary;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.UUID;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/**
 * The same five example cases every time, plus one payment where everything agrees. For
 * tests only: the dashboard uses {@link RandomExamples}. The network's side is {@code reconciliation/five-cases.csv};
 * this class makes our side of it through the real authorization and clearing code.
 *
 * <pre>
 * Payment    We approved   Our books               The network's file   Expected result
 * ok         $50           charged $50             $50                  agrees
 * missing    $80           held for 4 days         nothing              Missing clearing
 * unknown    nothing       nothing                 $42                  Unmatched presentment
 * twice      $60           charged $60             $60, twice           Duplicate presentment
 * amount     $100          held                    $120                 Amount mismatch
 * reversed   $75           cancelled               $75                  Reversal/clearing conflict
 * </pre>
 */
@Component
public class ExampleCases {

    static final String COMPANY = "Fixed reconciliation examples";

    private final CompanyService companies;
    private final CardService cards;
    private final AuthorizationService authorizations;
    private final ClearingService clearing;
    private final JdbcClient jdbc;

    public ExampleCases(CompanyService companies, CardService cards, AuthorizationService authorizations,
                        ClearingService clearing, JdbcClient jdbc) {
        this.companies = companies;
        this.cards = cards;
        this.authorizations = authorizations;
        this.clearing = clearing;
        this.jdbc = jdbc;
    }

    /**
     * Makes the payments and returns the network's file for them, ready to reconcile.
     *
     * @param tag goes into every id, so the examples can be loaded more than once
     */
    @Transactional
    public String create(String tag) {
        UUID company = companies.list().stream().filter(c -> c.name().equals(COMPANY)).findFirst()
                .map(CompanySummary::id).orElseGet(() -> companies.create(COMPANY).id());
        companies.fund(company, 50_000);
        UUID card = cards.listForCompany(company).stream()
                .filter(c -> c.status() == CardStatus.ACTIVE).findFirst().map(Card::id)
                .orElseGet(() -> cards.create(company, "Example Card", null).id());

        clearing.capture(approve(card, tag, "ok", 5_000), "clr-" + tag + "-ok", 5_000, true);

        UUID missing = approve(card, tag, "missing", 8_000);
        jdbc.sql("UPDATE authorizations SET created_at = now() - interval '4 days' WHERE id = :id")
                .param("id", missing).update();

        clearing.capture(approve(card, tag, "twice", 6_000), "clr-" + tag + "-twice", 6_000, true);
        approve(card, tag, "amount", 10_000);
        clearing.reverse(approve(card, tag, "reversed", 7_500));

        Instant now = Instant.now();
        return networkFile().replace("{tag}", tag)
                .replace("{date}", LocalDate.ofInstant(now, ZoneOffset.UTC).toString())
                .replace("{cutoff}", now.toString());
    }

    private UUID approve(UUID card, String tag, String name, long cents) {
        AuthorizationResponse answer = authorizations.authorize(new AuthorizationRequest("auth-" + tag + "-" + name,
                card, cents, "USD", new AuthorizationRequest.Merchant("Example: " + name, "5812", "US")));
        if (!answer.approved()) {
            throw new IllegalStateException("The example card was declined: " + answer.declineReason());
        }
        return answer.authorizationId();
    }

    private static String networkFile() {
        try {
            return new ClassPathResource("reconciliation/five-cases.csv").getContentAsString(StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
