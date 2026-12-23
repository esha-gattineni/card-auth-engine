# Design decisions

Short notes on why things are built this way. Interviewers ask about exactly these, so keep this file updated as you go.

**1. Money is stored as integer cents.**
Floats can't represent amounts like 0.10 exactly, so they round wrong. `bigint` cents never do. In Java, the `Money` type wraps a `long` of cents, throws on overflow instead of wrapping around, and refuses to add USD to EUR.

**2. Double-entry ledger, with balances derived from it.**
Every movement is a transaction whose entries add up to zero. Money is never created or destroyed, only moved. A company has two accounts: `available` (can spend) and `held` (set aside for approved swipes). Approving a swipe moves money from available to held; the final charge moves it from held to the network.

**3. The database enforces the money rules, not only the app.**
Triggers reject unbalanced transactions, overdrafts, and edits to ledger history. A bug in the API can return an error, but it can't corrupt the books. `db/tests/ledger_invariants.sql` proves each rule.

**4. The ledger is append-only.**
Mistakes are fixed with a new, opposite transaction, never by editing old rows. That gives a full audit trail for free.

**5. Simultaneous swipes are handled with row locks.**
- The **card row** is locked during authorization, so two swipes on the same card can't both squeeze under the monthly limit.
- The **company's available account** row is locked before spending, so two cards at the same company can't both spend the last $50.

Locks are always taken in the same order (card, then account, then authorization) to avoid deadlocks. I chose this over optimistic retries because swipes on one card are rarely simultaneous, so waiting is cheap and the code stays simple. *(Tested: two simultaneous $30 holds against a $40 balance → one approved, one rejected.)*

**6. Duplicate swipes are safe (idempotency).**
`network_auth_id`, `network_capture_id`, and `network_refund_id` are unique. Sending the same message twice returns the original answer instead of doing the work again.

**7. A decline is a normal 200 response.**
To the network, "no" is a valid answer. HTTP errors are only for broken requests.

**8. Holds expire after 7 days** (`HOLD_EXPIRY_DAYS`) if the merchant never sends the final charge.

**9. Final charges can be up to 20% above the hold** (`OVERCAPTURE_PERCENT`), for tips.

**10. Refunds don't restore the card's monthly limit.** It's a simpler rule and matches how many corporate card products work.

**11. Monthly limits reset on the 1st, in UTC.** A per-company timezone would be more accurate and is a known simplification.

**12. Plain SQL (Spring `JdbcClient`) instead of JPA/Hibernate.**
The hard part of this system is locking and transactions (`FOR UPDATE`, lock order, deferred checks). Writing the SQL by hand makes every lock visible and easy to explain. An ORM would hide exactly the parts that matter.

**13. Schema changes go through Flyway migrations.**
Tables are created by versioned files in `src/main/resources/db/migration`, run automatically on startup. Never edit a migration that has already run; add a new `V2__...sql` instead.

**14. Tests run against a real Postgres (Testcontainers), not an in-memory fake.**
The money rules live in Postgres triggers and constraints, so the tests have to run on Postgres to mean anything.

**15. One lock order everywhere, so no deadlocks.**
Before writing ledger entries, `LedgerService.post` locks every account involved in one fixed order: company "available" accounts first, then other company accounts, then system accounts, ties by id. A swipe locks the card and then the company's available account; a capture locks the authorization and then accounts in that same order. *(Tested: 40 holds and 40 releases on the same company at once, zero deadlocks, books exact.)*

**16. Rules are pure functions, and the expensive inputs are lazy.**
`AuthorizationRules` has no database code, so every rule is unit-tested in isolation. This month's spend and the available balance are passed in as suppliers, so a swipe on a frozen card never runs the spend query and never locks the company's money.

**17. Live events are sent after commit, on their own thread.**
The dashboard never sees a decision that later rolled back, and a slow browser can never slow down a swipe.

**18. Demo data loads itself.**
On startup, if there are no companies, the app loads `db/demo/seed.sql`. A fresh deploy is immediately usable. Turn off with `DEMO_SEED=false`.

**19. When the engine is down, the network stands in, and we honour it.**
Approvals the card network made on our behalf are recorded exactly as made, even ones our engine would have declined. Our engine still runs its own rules on each one, so the catch-up report shows every disagreement. Details: [stand-in.md](stand-in.md).

**20. Money fronted during an outage has its own account.**
If a company was short, the gap comes from a `stand_in_exposure` system account instead of letting the company's balance go negative. That keeps `no_overdraft` absolute and makes the bank's risk a number you can read off the ledger. When a hold is released, fronted money goes back to that account first.

**21. The phone terminal uses the same path as a real swipe.**
`POST /terminal/payments` goes through the card network gateway and the authorization engine like any other swipe; it isn't a shortcut. That's why it also falls back to stand-in during an outage.

**22. Velocity limits count approved swipes only, in the database, under the card lock.**
A burst of declines can't lock a cardholder out, and two simultaneous swipes can't both slip under the limit (the card row lock already serializes them). One indexed query per window, and only when every cheaper rule has passed. A running counter would be faster at scale; at this size the query keeps the rule exact and easy to explain.

**23. Card testing is caught before any of the card's own rules, and only looks at tiny amounts.**
A tester doesn't care about the card's categories, so the check runs right after "card is active". Amounts over $2 skip it entirely, so normal swipes pay nothing. A tested card is frozen (its number is known to be compromised); cards tested at a merchant aren't (their owners are victims), the merchant's tiny swipes are declined instead.

**24. Every rules change is a version, and every decision is stamped with one.**
Same reasoning as the append-only ledger: you should be able to answer "which rules made this decision?" for any swipe, forever. Versions are append-only by trigger; rollback is a new version.

**25. Shadow and backtest use the same rules function as the live path.**
`AuthorizationRules.evaluate` is pure, so the shadow draft runs in the live transaction with the same inputs, and the backtest replays history through it with simulated totals. Neither can drift from what the engine would really decide. The shadow draft reads the balance without a lock, so it never adds contention.

**26. A person's approval of an agent purchase is a rule check, not an override.**
The approval is passed into the same authorization path and shows up on the receipt. Budget, funds and expiry are checked again at that moment. A conditional update claims the approval, so it can be swiped only once.

**27. Two-person approval is a database rule, not only an `if`.**
A check constraint refuses to send a payment that needs approval unless someone other than its creator approved it. The threshold counts everything to that supplier in 24 hours, under a lock on the supplier, so neither splitting a payment nor sending the pieces at the same instant gets around it.

**28. Money sent to a bank is "in transit" until the bank answers.**
It has its own ledger account, so at any moment you can see how much has left companies and not arrived. A payment can come back even after it settled, so a return is a new, opposite transaction from wherever the money got to.

**29. A disputed charge is credited first and argued about later, and the bank carries the risk.**
The credit comes from a `dispute_credits` account. If the company loses after spending the credit, we take back what's there and the rest stays on that account as the bank's loss. Same idea as decision 20: balances never go below zero, and the risk is a number you can read off the ledger.

**30. Settlement only reports differences; it never fixes them.**
If the code could "correct" the books to match a file, a bad file would corrupt them. A person explains each difference and the explanation is kept.

**31. Statements have no table.**
They are computed from the ledger on each request, in one consistent snapshot, so they can't drift from it. The cost is a bigger query; at scale you'd save the closing balance of each finished month.

## Known simplifications (say these out loud in interviews)
- No authentication. Every endpoint is open, including the simulator, because this is a public demo. A real issuer would authenticate the network with mutual TLS and the dashboard with user logins.
- The two system accounts (funding source, network settlement) are "hot rows": every top-up locks one, every capture locks the other. At real scale you'd split them per partition or stop tracking a running balance on them.
- Because there are no logins, "who approved this" is a name the caller sends. The two-person rule is only as strong as the login system a real product would put in front of it.
- The bank is simulated: payments settle after 20 seconds instead of a business day, and accounts ending in 0000 bounce.
- Dispute rules are simplified. Real networks have different deadlines and more rounds per reason.
- One currency (USD).
- The card network is simulated; there's no real Visa or Mastercard connection.
- A real issuer must pay a valid capture even if the company is out of money. Here the capture fails instead.
- `card_spend_this_month` sums rows on every swipe. At large scale you'd keep a running total per card per month. Velocity windows work the same way.
- Card-testing thresholds are global, not per company or per merchant category.
- The backtest assumes every swipe that wasn't declined for insufficient funds had the money, because the company's balance at the time depended on other cards too.
