package com.cardauth.engine.reconciliation;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.http.MediaType.APPLICATION_JSON;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.cardauth.engine.authorization.AuthStatus;
import com.cardauth.engine.authorization.AuthorizationRepository;
import com.cardauth.engine.authorization.AuthorizationService;
import com.cardauth.engine.authorization.ClearingService;
import com.cardauth.engine.error.ApiException;
import com.cardauth.engine.ledger.LedgerService;
import com.cardauth.engine.reconciliation.ReconciliationRun.Discrepancy;
import com.cardauth.engine.security.AccountService;
import com.cardauth.engine.security.Caller;
import com.cardauth.engine.support.PostgresTestBase;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;

/**
 * The five reconciliation cases, on the data in {@link ExampleCases} and five-cases.csv.
 * The database is shared with other tests, so everything is looked up by this test's own tag.
 */
class ReconciliationTest extends PostgresTestBase {

    private static int next = 0;

    private static Caller maya;

    @Autowired
    ExampleCases examples;

    @Autowired
    ReconciliationService reconciliation;

    @Autowired
    AuthorizationService authorizations;

    @Autowired
    AuthorizationRepository authorizationRows;

    @Autowired
    ClearingService clearing;

    @Autowired
    LedgerService ledger;

    @Autowired
    AccountService accounts;

    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    MockMvc mvc;

    String tag;
    String file;

    @BeforeEach
    void theFiveCases() {
        if (maya == null) {
            var user = accounts.createUser("maya-" + UUID.randomUUID() + "@test.local", "Maya Chen", "a long password", null);
            maya = new Caller(user.id(), user.name(), user.role(), null, null);
        }
        tag = "test" + ++next;
        file = examples.create(tag);
    }

    // ---- detect and explain ---------------------------------------------

    @Test
    void anApprovalTheNetworkNeverChargedIsMissingClearing() {
        Discrepancy d = find(process(file), "missing");
        assertThat(d.kind()).isEqualTo(DiscrepancyKind.MISSING_CLEARING);
        assertThat(d.approvedMinor()).isEqualTo(8_000);
        assertThat(d.presentedMinor()).isNull();
        assertThat(d.explanation()).contains("USD 80.00", "still held", "never sent");
    }

    @Test
    void aClearingRecordWithNoApprovalIsAnUnmatchedPresentment() {
        Discrepancy d = find(process(file), "unknown");
        assertThat(d.kind()).isEqualTo(DiscrepancyKind.UNMATCHED_PRESENTMENT);
        assertThat(d.authorizationId()).isNull();
        assertThat(d.explanation()).contains("USD 42.00", "no record of approving");
    }

    @Test
    void theSameClearingRecordTwiceIsADuplicatePresentment() {
        Discrepancy d = find(process(file), "twice"); // exactly one: the first copy is fine
        assertThat(d.kind()).isEqualTo(DiscrepancyKind.DUPLICATE_PRESENTMENT);
        assertThat(d.explanation()).contains("already sent", "USD 60.00");
    }

    @Test
    void approving100AndClearing120IsAnAmountMismatch() {
        Discrepancy d = find(process(file), "amount");
        assertThat(d.kind()).isEqualTo(DiscrepancyKind.AMOUNT_MISMATCH);
        assertThat(d.approvedMinor()).isEqualTo(10_000);
        assertThat(d.presentedMinor()).isEqualTo(12_000);
        assertThat(d.explanation()).contains("approved USD 100.00", "charged USD 120.00", "USD 20.00 more");
    }

    @Test
    void chargingACancelledPaymentIsAReversalClearingConflict() {
        Discrepancy d = find(process(file), "reversed");
        assertThat(d.kind()).isEqualTo(DiscrepancyKind.REVERSAL_CLEARING_CONFLICT);
        assertThat(d.explanation()).contains("cancelled", "USD 75.00");
    }

    @Test
    void aPaymentBothSidesAgreeOnIsNotReported() {
        ReconciliationRun run = process(file);
        assertThat(mine(run)).hasSize(5).noneMatch(d -> d.networkAuthId().endsWith("-ok"));
        assertThat(run.matched()).isEqualTo(2); // ok, and the first copy of the one sent twice
        assertThat(run.presentments()).isEqualTo(6);
        assertThat(run.presentedMinor()).isEqualTo(40_700);
    }

    @Test
    void aRecordRepeatedInALaterFileIsAlsoADuplicate() {
        process(file);
        Discrepancy d = find(process(fileOf("clr-" + tag + "-ok,auth-" + tag + "-ok,5000")), "ok");
        assertThat(d.kind()).isEqualTo(DiscrepancyKind.DUPLICATE_PRESENTMENT);
    }

    @Test
    void aChargeInOurBooksThatTheFileLeavesOutIsMissingClearing() {
        UUID auth = authorizedNow(4_000);
        clearing.capture(auth, "clr-" + tag + "-left-out", 4_000, true);
        Discrepancy d = process(fileOf()).discrepancies().stream()
                .filter(x -> auth.equals(x.authorizationId())).findFirst().orElseThrow();
        assertThat(d.kind()).isEqualTo(DiscrepancyKind.MISSING_CLEARING);
        assertThat(d.bookedMinor()).isEqualTo(4_000);
    }

    @Test
    void anApprovalFromTodayIsNotLateYet() {
        UUID auth = authorizedNow(4_000);
        assertThat(process(fileOf()).discrepancies()).noneMatch(d -> auth.equals(d.authorizationId()));
    }

    @Test
    void anOpenProblemIsNotReportedAgainByTheNextFile() {
        process(file);
        assertThat(mine(process(fileOf()))).isEmpty();
    }

    @Test
    void aTipOurBooksAlreadyAcceptedAgrees() {
        UUID auth = authorizedNow(10_000);
        clearing.capture(auth, "clr-" + tag + "-tip", 11_500, true);
        String networkId = authorizationRows.findView(auth).orElseThrow().networkAuthId();
        ReconciliationRun run = process(fileOf("clr-" + tag + "-tip," + networkId + ",11500"));
        assertThat(run.discrepancies()).noneMatch(d -> auth.equals(d.authorizationId()));
        assertThat(run.matched()).isEqualTo(1);
    }

    @Test
    void theSameFileTwiceIsProcessedOnceEvenAtTheSameMoment() throws Exception {
        try (var pool = Executors.newFixedThreadPool(8)) {
            List<Future<ReconciliationRun>> all = pool.invokeAll(
                    java.util.Collections.nCopies(8, (Callable<ReconciliationRun>) () -> process(file)));
            for (Future<ReconciliationRun> run : all) {
                assertThat(run.get().id()).isEqualTo(all.getFirst().get().id());
            }
        }
        assertThat(jdbc.queryForObject("SELECT count(*) FROM presentments WHERE clearing_id = ?", Integer.class,
                "clr-" + tag + "-ok")).isEqualTo(1);
    }

    @Test
    void findingProblemsNeverMovesMoney() {
        Object before = ledgerState();
        process(file);
        assertThat(ledgerState()).isEqualTo(before);
    }

    // ---- resolve ----------------------------------------------------------

    @Test
    void aNoteAloneNeverMovesMoney() {
        ReconciliationRun run = process(file);
        Object before = ledgerState();
        for (Discrepancy d : mine(run)) {
            reconciliation.resolve(d.id(), maya, "Asked the network about it", false);
        }
        assertThat(ledgerState()).isEqualTo(before);
        assertThat(mine(reconciliation.get(run.id()))).allSatisfy(d -> {
            assertThat(d.resolvedBy()).isEqualTo("Maya Chen");
            assertThat(d.resolvedAt()).isNotNull();
            assertThat(d.booksAction()).isEqualTo("none");
            assertThat(d.ledgerTransactionIds()).isEmpty();
        });
    }

    @Test
    void correctingAMissingClearingGivesTheHeldMoneyBack() {
        Discrepancy d = correct("missing");
        assertThat(d.booksAction()).isEqualTo("hold_released");
        assertAuthorization(d, AuthStatus.REVERSED, 0, 0);
        assertLedgerEntry(d, "hold_release");
    }

    @Test
    void correctingTheAmountChargesTheHoldPlusTheExtra() {
        Discrepancy d = correct("amount");
        assertThat(d.booksAction()).isEqualTo("charge_recorded");
        assertAuthorization(d, AuthStatus.CAPTURED, 0, 12_000);
        assertLedgerEntry(d, "capture");
    }

    @Test
    void correctingAReversalConflictAddsACompensatingEntryAndKeepsTheOldOnes() {
        Discrepancy d = correct("reversed");
        assertThat(d.booksAction()).isEqualTo("charge_corrected");
        assertThat(d.correctionMinor()).isEqualTo(7_500);
        assertAuthorization(d, AuthStatus.CAPTURED, 0, 7_500);
        assertLedgerEntry(d, "clearing_correction");
        assertThat(jdbc.queryForList("SELECT kind FROM ledger_transactions WHERE reference_id = ? ORDER BY created_at",
                String.class, d.authorizationId())).containsExactly("auth_hold", "hold_release", "clearing_correction");
    }

    @Test
    void aWrongChargeInOurBooksIsCorrectedByTheDifference() {
        UUID auth = authorizedNow(5_000);
        clearing.capture(auth, "clr-" + tag + "-wrong", 5_000, true);
        String networkId = authorizationRows.findView(auth).orElseThrow().networkAuthId();
        ReconciliationRun run = process(fileOf("clr-" + tag + "-wrong," + networkId + ",4400"));
        Discrepancy d = run.discrepancies().stream().filter(x -> auth.equals(x.authorizationId())).findFirst().orElseThrow();
        assertThat(d.kind()).isEqualTo(DiscrepancyKind.AMOUNT_MISMATCH);

        reconciliation.resolve(d.id(), maya, "The network is right", true);

        Discrepancy after = byId(run.id(), d.id());
        assertThat(after.correctionMinor()).isEqualTo(-600);
        assertAuthorization(after, AuthStatus.CAPTURED, 0, 4_400);
    }

    @Test
    void aChargeTheNetworkNeverSentIsGivenBack() {
        UUID auth = authorizedNow(4_000);
        clearing.capture(auth, "clr-" + tag + "-left-out", 4_000, true);
        ReconciliationRun run = process(fileOf());
        Discrepancy d = run.discrepancies().stream().filter(x -> auth.equals(x.authorizationId())).findFirst().orElseThrow();

        reconciliation.resolve(d.id(), maya, "The merchant never charged it", true);

        assertThat(byId(run.id(), d.id()).correctionMinor()).isEqualTo(-4_000);
        assertAuthorization(d, AuthStatus.REVERSED, 0, 0);
        // And it's settled: the next file doesn't report it again
        assertThat(process(fileOf()).discrepancies()).noneMatch(x -> auth.equals(x.authorizationId()));
    }

    @Test
    void aCorrectionCannotGoAboveTheTipLimit() {
        ReconciliationRun run = process(fileOf("clr-" + tag + "-big,auth-" + tag + "-amount,12001",
                "clr-" + tag + "-big2,auth-" + tag + "-reversed,9001"));
        assertRefused("over_capture_limit", find(run, "amount"));
        assertRefused("over_capture_limit", find(run, "reversed"));
    }

    @Test
    void aDuplicateAndAnUnmatchedRecordHaveNothingToCorrect() {
        ReconciliationRun run = process(file);
        for (String name : List.of("twice", "unknown")) {
            assertRefused("nothing_to_correct", find(run, name));
        }
    }

    @Test
    void booksAreLeftAloneIfTheMissingRecordHasArrivedSince() {
        ReconciliationRun run = process(file);
        process(fileOf("clr-" + tag + "-late,auth-" + tag + "-missing,8000"));
        assertRefused("clearing_arrived", find(run, "missing"));
    }

    @Test
    void booksAreLeftAloneIfTheChargeWasRecordedSince() {
        Discrepancy d = find(process(file), "amount");
        clearing.capture(d.authorizationId(), d.clearingId(), 12_000, true);
        assertRefused("books_already_match", d);
    }

    @Test
    void twoPeopleResolvingAtOnceCorrectTheBooksOnce() throws Exception {
        Discrepancy d = find(process(file), "reversed");
        int resolved = 0;
        try (var pool = Executors.newFixedThreadPool(6)) {
            for (Future<Boolean> f : pool.invokeAll(java.util.Collections.nCopies(6, (Callable<Boolean>) () -> {
                try {
                    reconciliation.resolve(d.id(), maya, "Accepted", true);
                    return true;
                } catch (ApiException e) {
                    assertThat(e.code()).isEqualTo("already_resolved");
                    return false;
                }
            }))) {
                resolved += f.get() ? 1 : 0;
            }
        }
        assertThat(resolved).isEqualTo(1);
        assertAuthorization(d, AuthStatus.CAPTURED, 0, 7_500);
    }

    @Test
    void theDatabaseItselfProtectsTheAuditTrail() {
        Discrepancy d = correct("reversed");
        assertThatThrownBy(() -> jdbc.update("UPDATE discrepancies SET resolution_note = 'x' WHERE id = ?", d.id()))
                .isInstanceOf(DataAccessException.class).hasStackTraceContaining("audit trail");
        assertThatThrownBy(() -> jdbc.update("DELETE FROM discrepancies WHERE id = ?", d.id()))
                .isInstanceOf(DataAccessException.class).hasStackTraceContaining("audit trail");
        assertThatThrownBy(() -> jdbc.update("DELETE FROM presentments WHERE clearing_id = ?", d.clearingId()))
                .isInstanceOf(DataAccessException.class).hasStackTraceContaining("append-only");
    }

    // ---- over HTTP ----------------------------------------------------------

    @Test
    void uploadAndResolveOverHttp() throws Exception {
        mvc.perform(post("/reconciliation/files").contentType("text/csv").content(file))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.presentments").value(6))
                .andExpect(jsonPath("$.discrepancies[?(@.network_auth_id == 'auth-" + tag + "-reversed')].kind")
                        .value("reversal_clearing_conflict"));
        String url = "/reconciliation/discrepancies/" + find(process(file), "reversed").id() + "/resolve";
        mvc.perform(post(url).contentType(APPLICATION_JSON).content("{\"note\": \" \"}"))
                .andExpect(status().isBadRequest());
        String body = "{\"by\": \"Someone else\", \"note\": \"Merchant confirmed\", \"correct_books\": true}";
        mvc.perform(post(url).contentType(APPLICATION_JSON).content(body)).andExpect(status().isOk());
        mvc.perform(post(url).contentType(APPLICATION_JSON).content(body)).andExpect(status().isConflict());

        // Signed with the login (the demo's bank admin), even if the request claims another name
        assertThat(find(process(file), "reversed").resolvedBy()).isEqualTo("Bank admin");
        assertThat(jdbc.queryForObject("""
                SELECT u.email FROM discrepancies d JOIN app_users u ON u.id = d.resolved_by_user WHERE d.network_auth_id = ?
                """, String.class, "auth-" + tag + "-reversed")).isEqualTo("admin@demo.local");
    }

    @Test
    void aFileCutShortIsRejectedAndNothingIsSaved() throws Exception {
        mvc.perform(post("/reconciliation/files").contentType("text/csv").content(file.substring(0, file.indexOf("TRAILER"))))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error.code").value("invalid_clearing_file"));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM presentments WHERE clearing_id LIKE ?", Integer.class,
                "clr-" + tag + "-%")).isZero();
    }

    // ---- helpers --------------------------------------------------------------

    private ReconciliationRun process(String text) {
        return reconciliation.process(text);
    }

    /** Resolves one example by correcting the books, and checks the ledger is still healthy. */
    private Discrepancy correct(String name) {
        ReconciliationRun run = process(file);
        Discrepancy d = find(run, name);
        reconciliation.resolve(d.id(), maya, "Checked with the merchant", true);
        assertThat(ledger.health().healthy()).isTrue();
        return byId(run.id(), d.id());
    }

    private void assertRefused(String code, Discrepancy d) {
        Object before = ledgerState();
        assertThatThrownBy(() -> reconciliation.resolve(d.id(), maya, "Fix it", true))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.code()).isEqualTo(code));
        assertThat(ledgerState()).isEqualTo(before);
        assertThat(byId(d.runId(), d.id()).isResolved()).isFalse();
    }

    private void assertAuthorization(Discrepancy d, AuthStatus status, long held, long captured) {
        var auth = authorizationRows.findRecord(d.authorizationId()).orElseThrow();
        assertThat(auth.status()).isEqualTo(status);
        assertThat(auth.heldMinor()).isEqualTo(held);
        assertThat(auth.capturedMinor()).isEqualTo(captured);
    }

    private void assertLedgerEntry(Discrepancy d, String kind) {
        assertThat(d.ledgerTransactionIds()).hasSize(1);
        assertThat(jdbc.queryForObject("SELECT kind FROM ledger_transactions WHERE id = ?", String.class,
                d.ledgerTransactionIds().getFirst())).isEqualTo(kind);
    }

    /** Every ledger entry and every authorization's money, as one comparable value. */
    private Object ledgerState() {
        return jdbc.queryForMap("""
                SELECT (SELECT count(*) FROM ledger_entries) AS entries,
                       (SELECT md5(string_agg(id || ':' || balance_minor, ',' ORDER BY id)) FROM accounts) AS balances,
                       (SELECT md5(string_agg(id || ':' || status || held_minor || '/' || captured_minor, ',' ORDER BY id))
                          FROM authorizations) AS authorizations
                """);
    }

    private UUID authorizedNow(long cents) {
        return authorizations.authorize(swipe(newCard(newCompany(50_000), null).id(), cents, "5812")).authorizationId();
    }

    private String fileOf(String... lines) {
        long total = 0;
        for (String line : lines) {
            total += Long.parseLong(line.substring(line.lastIndexOf(',') + 1));
        }
        Instant now = Instant.now();
        return "HEADER," + LocalDate.ofInstant(now, ZoneOffset.UTC) + "," + now + "\n"
                + String.join("\n", lines) + "\nTRAILER," + lines.length + "," + total + "\n";
    }

    private Discrepancy find(ReconciliationRun run, String name) {
        return mine(run).stream().filter(d -> d.networkAuthId().equals("auth-" + tag + "-" + name))
                .collect(java.util.stream.Collectors.collectingAndThen(java.util.stream.Collectors.toList(), found -> {
                    assertThat(found).hasSize(1);
                    return found.getFirst();
                }));
    }

    private Discrepancy byId(UUID runId, UUID id) {
        return reconciliation.get(runId).discrepancies().stream().filter(d -> d.id().equals(id)).findFirst().orElseThrow();
    }

    private List<Discrepancy> mine(ReconciliationRun run) {
        return run.discrepancies().stream().filter(d -> d.networkAuthId().startsWith("auth-" + tag + "-")).toList();
    }
}
