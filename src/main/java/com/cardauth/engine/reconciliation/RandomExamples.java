package com.cardauth.engine.reconciliation;

import com.cardauth.engine.authorization.AuthorizationRequest;
import com.cardauth.engine.authorization.AuthorizationResponse;
import com.cardauth.engine.authorization.AuthorizationService;
import com.cardauth.engine.authorization.ClearingService;
import com.cardauth.engine.card.Card;
import com.cardauth.engine.card.CardControls;
import com.cardauth.engine.card.CardService;
import com.cardauth.engine.card.CardStatus;
import com.cardauth.engine.company.CompanyService;
import com.cardauth.engine.company.CompanyService.CompanySummary;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedList;
import java.util.List;
import java.util.Queue;
import java.util.Random;
import java.util.Set;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/**
 * Example mismatches for the dashboard's button, different every time. There is always one of each
 * kind, but the shops, the amounts and what went wrong are picked at random:
 *
 * <pre>
 * Kind                        What may have happened
 * Missing clearing            the shop never charged it, or the network left our charge out, or see below
 * Unmatched presentment       a payment we never saw, or one we declined, or see below
 * (both)                      one payment, but the network charged it under a different payment id
 * Duplicate presentment       sent twice with the same amount, or with a different one the second time
 * Amount mismatch             a tip or a smaller charge we didn't record, a charge over the limit,
 *                             a second charge that takes the total over it, or a wrong amount in our books
 * Reversal/clearing conflict  cancelled and charged anyway, sometimes after paying again
 * </pre>
 *
 * Our side is made with the real authorization and clearing code. The ids say nothing about what
 * went wrong, because the AI investigator sees them too.
 */
@Component
public class RandomExamples {

    /** @param leftOut charges in our books that the file is missing on purpose */
    record Example(String file, Set<String> leftOut) {
    }

    /** A made-up shop, and the usual price range there in dollars. */
    private record Shop(String name, String mcc, int from, int to) {
    }

    private static final List<Shop> SHOPS = List.of(
            new Shop("Juniper Table", "5812", 35, 180),
            new Shop("Blue Lantern Noodles", "5812", 18, 90),
            new Shop("Copper Kettle Coffee", "5814", 12, 40),
            new Shop("Green Basket Market", "5411", 20, 160),
            new Shop("Harbor Street Fuel", "5541", 25, 95),
            new Shop("Pinecrest Inn", "7011", 110, 250),
            new Shop("Paper Lane Books", "5942", 14, 85),
            new Shop("Volt & Wire Electronics", "5732", 40, 250),
            new Shop("Fern & Thread Clothing", "5651", 30, 210),
            new Shop("Oakfield Pharmacy", "5912", 12, 70),
            new Shop("Inkwell Office Supply", "5943", 16, 190),
            new Shop("Hinge & Hammer Hardware", "5251", 15, 220),
            new Shop("Marigold Flowers", "5992", 25, 120),
            new Shop("Swift City Cabs", "4121", 13, 75));

    private static final Shop CASINO = new Shop("Silver Clover Casino", "7995", 40, 240);

    private static final String COMPANY = "Reconciliation examples";
    private static final CardControls NO_GAMBLING =
            new CardControls(null, null, null, List.of(CASINO.mcc()));

    /** More than one set of examples can spend, so the card is never declined for lack of money. */
    private static final long FUNDS_MINOR = 300_000;

    private final CompanyService companies;
    private final CardService cards;
    private final AuthorizationService authorizations;
    private final ClearingService clearing;
    private final JdbcClient jdbc;

    public RandomExamples(CompanyService companies, CardService cards, AuthorizationService authorizations,
                          ClearingService clearing, JdbcClient jdbc) {
        this.companies = companies;
        this.cards = cards;
        this.authorizations = authorizations;
        this.clearing = clearing;
        this.jdbc = jdbc;
    }

    @Transactional
    public Example create() {
        return create(Long.toString(System.currentTimeMillis(), 36), new Random());
    }

    /**
     * Makes the payments and returns the network's file for them, ready to reconcile.
     *
     * @param tag goes into every id, so that no two sets share one
     */
    @Transactional
    Example create(String tag, Random random) {
        UUID company = companies.list().stream().filter(c -> c.name().equals(COMPANY)).findFirst()
                .map(CompanySummary::id).orElseGet(() -> companies.create(COMPANY).id());
        companies.fund(company, FUNDS_MINOR);
        return new Builder(tag, random, company).build();
    }

    /** A card nobody has changed the rules of, because visitors can edit the example cards. */
    private UUID card(UUID company, String name, CardControls controls) {
        return cards.listForCompany(company).stream()
                .filter(c -> c.status() == CardStatus.ACTIVE && c.controls().equals(controls)).findFirst().map(Card::id)
                .orElseGet(() -> {
                    UUID id = cards.create(company, name, null).id();
                    if (!controls.equals(CardControls.NONE)) {
                        cards.setControls(id, controls);
                    }
                    return id;
                });
    }

    /** One set of examples while it's being made. */
    private final class Builder {

        private final String tag;
        private final Random random;
        private final UUID company;
        private final UUID card;
        private final Queue<Shop> shops;
        private final Set<Object> used = new HashSet<>();
        private final Set<String> leftOut = new HashSet<>();

        /** The network's records. Those of one payment stay together, in order. */
        private final List<List<Presentment>> records = new ArrayList<>();

        Builder(String tag, Random random, UUID company) {
            this.tag = tag;
            this.random = random;
            this.company = company;
            this.card = card(company, "Example Card", CardControls.NONE);
            List<Shop> shuffled = new ArrayList<>(SHOPS);
            Collections.shuffle(shuffled, random);
            this.shops = new LinkedList<>(shuffled);
        }

        Example build() {
            int ordinary = 2 + random.nextInt(2);
            for (int i = 0; i < ordinary; i++) {
                Payment p = approve();
                send(charge(p, p.cents));
            }
            if (random.nextInt(3) == 0) {
                paymentIdChanged();
            } else {
                oneOf(this::neverCharged, this::chargeLeftOut);
                oneOf(this::unknownPayment, this::chargedAfterDecline);
            }
            oneOf(this::sentTwice, this::sentTwiceWithAnotherAmount);
            oneOf(this::tipNotRecorded, this::smallerChargeNotRecorded, this::overTheLimit,
                    this::secondChargeOverTheLimit, this::wrongAmountInOurBooks);
            oneOf(this::chargedAfterCancel, this::cancelledAndPaidAgain);

            Collections.shuffle(records, random);
            // The database's clock, because it also put the times on the charges above
            Instant now = jdbc.sql("SELECT clock_timestamp()").query(OffsetDateTime.class).single().toInstant();
            String file = new ClearingFile(LocalDate.ofInstant(now, ZoneOffset.UTC), now,
                    records.stream().flatMap(List::stream).toList()).toCsv();
            return new Example(file, Set.copyOf(leftOut));
        }

        // ---- missing clearing, unmatched presentment ----------------------------

        private void neverCharged() {
            makeOld(approve());
        }

        private void chargeLeftOut() {
            Payment p = approve();
            leftOut.add(charge(p, p.cents).clearingId());
        }

        private void unknownPayment() {
            Shop shop = shops.remove();
            send(new Presentment(id("clr"), id("auth"), amount(shop)));
        }

        private void chargedAfterDecline() {
            UUID noGambling = card(company, "Example Card, no gambling", NO_GAMBLING);
            String authId = id("auth");
            long cents = amount(CASINO);
            if (authorize(noGambling, authId, CASINO, cents).approved()) {
                throw new IllegalStateException("The example payment should have been declined");
            }
            send(new Presentment(id("clr"), authId, cents));
        }

        private void paymentIdChanged() {
            Payment p = approve();
            makeOld(p);
            send(new Presentment(id("clr"), id("auth"), p.cents));
        }

        // ---- duplicate presentment ----------------------------------------------

        private void sentTwice() {
            Payment p = approve();
            Presentment record = charge(p, p.cents);
            send(record, record);
        }

        private void sentTwiceWithAnotherAmount() {
            Payment p = approve();
            Presentment record = charge(p, p.cents);
            send(record, new Presentment(record.clearingId(), record.networkAuthId(), percent(p.cents, 104, 116)));
        }

        // ---- amount mismatch. The limit is 120% of the approval ------------------

        private void tipNotRecorded() {
            Payment p = approve();
            send(new Presentment(id("clr"), p.authId, percent(p.cents, 108, 118)));
        }

        private void smallerChargeNotRecorded() {
            Payment p = approve();
            send(new Presentment(id("clr"), p.authId, percent(p.cents, 55, 92)));
        }

        private void overTheLimit() {
            Payment p = approve();
            send(new Presentment(id("clr"), p.authId, percent(p.cents, 128, 170)));
        }

        private void secondChargeOverTheLimit() {
            Payment p = approve();
            long first = percent(p.cents, 55, 75);
            Presentment recorded = new Presentment(id("clr"), p.authId, first);
            clearing.capture(p.id, recorded.clearingId(), first, false);
            send(recorded, new Presentment(id("clr"), p.authId, percent(p.cents, 70, 90)));
        }

        private void wrongAmountInOurBooks() {
            Payment p = approve();
            Presentment ours = charge(p, p.cents);
            long theirs = random.nextBoolean() ? percent(p.cents, 80, 95) : percent(p.cents, 105, 115);
            send(new Presentment(ours.clearingId(), p.authId, theirs));
        }

        // ---- reversal/clearing conflict -----------------------------------------

        private void chargedAfterCancel() {
            Payment p = approve();
            clearing.reverse(p.id);
            send(new Presentment(id("clr"), p.authId, p.cents));
        }

        private void cancelledAndPaidAgain() {
            Payment first = approve();
            clearing.reverse(first.id);
            Payment second = approve(first.shop, first.cents);
            send(charge(second, second.cents));
            send(new Presentment(id("clr"), first.authId, first.cents));
        }

        // ---- helpers ------------------------------------------------------------

        private record Payment(UUID id, String authId, Shop shop, long cents) {
        }

        private void oneOf(Runnable... choices) {
            choices[random.nextInt(choices.length)].run();
        }

        private void send(Presentment... ofOnePayment) {
            records.add(List.of(ofOnePayment));
        }

        private Payment approve() {
            Shop shop = shops.remove();
            return approve(shop, amount(shop));
        }

        private Payment approve(Shop shop, long cents) {
            String authId = id("auth");
            AuthorizationResponse answer = authorize(card, authId, shop, cents);
            if (!answer.approved()) {
                throw new IllegalStateException("The example card was declined: " + answer.declineReason());
            }
            return new Payment(answer.authorizationId(), authId, shop, cents);
        }

        private AuthorizationResponse authorize(UUID card, String authId, Shop shop, long cents) {
            return authorizations.authorize(new AuthorizationRequest(authId, card, cents, "USD",
                    new AuthorizationRequest.Merchant(shop.name(), shop.mcc(), "US")));
        }

        /** Charges it in our books, and returns the record that the network should send for it. */
        private Presentment charge(Payment p, long cents) {
            String clearingId = id("clr");
            clearing.capture(p.id, clearingId, cents, true);
            return new Presentment(clearingId, p.authId, cents);
        }

        /** Old enough to be late (3 days), but not so old that the hold runs out (7 days). */
        private void makeOld(Payment p) {
            jdbc.sql("UPDATE authorizations SET created_at = now() - make_interval(hours => :hours) WHERE id = :id")
                    .param("hours", 76 + random.nextInt(72)).param("id", p.id).update();
        }

        /** Never the same amount twice in one set, so that two payments can't look related by accident. */
        private long amount(Shop shop) {
            long cents;
            do {
                cents = random.nextLong(shop.from() * 100L, shop.to() * 100L);
            } while (!used.add(cents));
            return cents;
        }

        private long percent(long cents, int from, int to) {
            return cents * random.nextInt(from, to + 1) / 100;
        }

        private String id(String prefix) {
            String id;
            do {
                id = prefix + "-" + tag + "-" + random.nextInt(1_000, 10_000);
            } while (!used.add(id));
            return id;
        }
    }
}
