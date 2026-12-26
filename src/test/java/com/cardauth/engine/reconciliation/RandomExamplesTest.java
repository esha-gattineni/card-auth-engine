package com.cardauth.engine.reconciliation;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.cardauth.engine.card.CardControls;
import com.cardauth.engine.card.CardService;
import com.cardauth.engine.company.CompanyService;
import com.cardauth.engine.ledger.LedgerService;
import com.cardauth.engine.reconciliation.ReconciliationRun.Discrepancy;
import com.cardauth.engine.support.PostgresTestBase;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;

/** The examples are random, so this makes many sets and checks what must be true of every one. */
class RandomExamplesTest extends PostgresTestBase {

    private static final int SETS = 60;

    @Autowired
    RandomExamples examples;

    @Autowired
    ReconciliationService reconciliation;

    @Autowired
    EvidenceRepository evidence;

    @Autowired
    LedgerService ledger;

    @Autowired
    CompanyService companies;

    @Autowired
    CardService cards;

    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    MockMvc mvc;

    @Test
    void everySetHasOneMismatchOfEachKindAndEveryStoryComesUp() {
        Set<String> stories = new HashSet<>();
        for (int seed = 0; seed < SETS; seed++) {
            String tag = newTag();
            ReconciliationRun run = process(examples.create(tag, new Random(seed)));

            List<Discrepancy> found = mine(run, tag);
            assertThat(found).as("seed %d", seed).extracting(Discrepancy::kind)
                    .containsExactlyInAnyOrder(DiscrepancyKind.values());
            assertThat(run.matched()).as("seed %d", seed).isGreaterThanOrEqualTo(2);
            assertThat(found).allSatisfy(d ->
                    assertThat(d.networkAuthId()).as("says nothing about the answer").matches("auth-" + tag + "-\\d{4}"));
            assertThat(found).allSatisfy(d -> // the shop is known for every payment we have seen
                    assertThat(d.merchantName() == null).isEqualTo(d.authorizationId() == null));
            assertThat(found).filteredOn(d -> d.kind() == DiscrepancyKind.UNMATCHED_PRESENTMENT)
                    .as("never approved, even if we know the payment").allMatch(d -> d.approvedMinor() == null);
            found.forEach(d -> stories.add(story(d)));
        }
        assertThat(stories).containsExactlyInAnyOrder(
                "never charged", "left out of the file", "other payment id", "unknown", "declined",
                "sent twice", "sent twice, amount changed", "over the limit", "second charge over the limit",
                "tip", "smaller charge", "wrong amount in our books", "cancelled", "cancelled and paid again");
        assertThat(ledger.health().healthy()).isTrue();
    }

    @Test
    void theSameSeedMakesTheSameSetAndAnotherSeedMakesADifferentOne() {
        String one = amounts(examples.create(newTag(), new Random(1)));
        assertThat(amounts(examples.create(newTag(), new Random(1)))).isEqualTo(one);
        assertThat(amounts(examples.create(newTag(), new Random(2)))).isNotEqualTo(one);
    }

    @Test
    void theyStillWorkAfterSomeoneChangesTheRulesOfTheExampleCard() {
        process(examples.create(newTag(), new Random(1)));
        UUID company = companies.list().stream().filter(c -> c.name().equals("Reconciliation examples"))
                .findFirst().orElseThrow().id();
        cards.listForCompany(company).forEach(card ->
                cards.setControls(card.id(), new CardControls(1L, null, null, null)));

        String tag = newTag();
        assertThat(mine(process(examples.create(tag, new Random(1))), tag)).hasSize(5);
    }

    @Test
    void theButtonMakesADifferentFileEachTime() throws Exception {
        Map<String, List<Discrepancy>> sets = new HashMap<>();
        for (int i = 0; i < 2; i++) {
            String file = mvc.perform(post("/simulator/reconciliation-examples")).andExpect(status().isOk())
                    .andReturn().getResponse().getContentAsString();
            sets.put(amounts(file), reconciliation.process(file).discrepancies());
        }
        assertThat(sets).hasSize(2).allSatisfy((amounts, found) ->
                assertThat(found).extracting(Discrepancy::kind).contains(DiscrepancyKind.values()));
    }

    // ---- helpers ----------------------------------------------------------------

    /** Works out from the records what went wrong, like an investigator would. */
    private String story(Discrepancy d) {
        long approved = d.approvedMinor() == null ? 0 : d.approvedMinor();
        long presented = d.presentedMinor() == null ? 0 : d.presentedMinor();
        return switch (d.kind()) {
            case MISSING_CLEARING -> d.clearingId() != null ? "left out of the file"
                    : evidence.similar(d.id()).isEmpty() ? "never charged" : "other payment id";
            case UNMATCHED_PRESENTMENT -> d.authorizationId() != null ? "declined"
                    : evidence.similar(d.id()).isEmpty() ? "unknown" : "other payment id";
            case DUPLICATE_PRESENTMENT -> presented == d.bookedMinor() ? "sent twice" : "sent twice, amount changed";
            case AMOUNT_MISMATCH -> {
                boolean second = evidence.networkRecords(d.networkAuthId()).size() > 1;
                yield d.bookedMinor() > 0 ? "wrong amount in our books"
                        : second ? "second charge over the limit"
                        : presented < approved ? "smaller charge"
                        : presented <= approved * 120 / 100 ? "tip" : "over the limit";
            }
            case REVERSAL_CLEARING_CONFLICT -> jdbc.queryForObject("""
                    SELECT count(*) FROM authorizations a JOIN authorizations other
                        ON other.merchant_name = a.merchant_name AND other.amount_minor = a.amount_minor
                       AND other.card_id = a.card_id AND other.created_at = a.created_at AND other.id <> a.id
                     WHERE a.id = ?
                    """, Integer.class, d.authorizationId()) > 0 ? "cancelled and paid again" : "cancelled";
        };
    }

    private ReconciliationRun process(RandomExamples.Example example) {
        return reconciliation.process(example.file());
    }

    private static List<Discrepancy> mine(ReconciliationRun run, String tag) {
        return run.discrepancies().stream().filter(d -> d.networkAuthId().startsWith("auth-" + tag + "-")).toList();
    }

    private static String amounts(RandomExamples.Example example) {
        return amounts(example.file());
    }

    /** Only the amounts, because the ids and the time always differ. */
    private static String amounts(String file) {
        return ClearingFile.parse(file).presentments().stream().map(p -> String.valueOf(p.amountMinor())).toList().toString();
    }

    private static String newTag() {
        return UUID.randomUUID().toString().substring(0, 8);
    }
}
