# Card Authorization Engine

When someone swipes a company card, or an AI agent pays with one, this service decides **approve or decline** in milliseconds, sets the money aside, and charges the final amount later. It's a small version of the systems behind corporate cards like Ramp and Brex: spending rules per card, holds, tips, refunds, and a double-entry ledger where every cent is accounted for.

On top of that sit the tools a card issuer's risk team actually asks for: **velocity limits**, **card-testing detection** that freezes tested cards, and **safe rule changes** (versions, shadow mode on live traffic, backtests on history). And **cards for AI agents**, with a spending mandate, an AI check on every purchase, a person in the loop for big ones, and an MCP server so an agent can pay.

It also survives its own outages: when the engine goes down, the card network decides with backup rules, and when it comes back the engine catches up, honours every approval, and reports what it would have done differently.

**Live demo:** [card-auth-engine.vercel.app](https://card-auth-engine.vercel.app). Open it on a laptop and scan the QR code with your phone to pay from it.

![Live dashboard: receipts print as swipes are decided, coins move between accounts on a money map, and a QR code lets a phone act as the card terminal](docs/dashboard.png)

![Outage mode: the engine is down, the card network is deciding with backup rules, and receipts are stamped "by the card network"](docs/outage.png)

### Catching a card-testing attack

A leaked batch of cards makes tiny swipes at a donation site. A few get through, then the engine spots the pattern, freezes the tested card, blocks the merchant, and raises alerts.

![A card-testing attack: tiny swipes from leaked cards are declined as "Looks like card testing", the card is frozen, and alerts appear in the Card-testing defence panel](docs/card-testing-attack.gif)

### Testing a rule change before it goes live

Tighten a card's rules, backtest the draft against the last 30 days to see which past swipes it would have declined, then run it in shadow mode on live swipes. Each receipt shows what the shadow rules would have done.

![Editing a card's rules, backtesting them against 30 days of swipes, then running them in shadow mode on new swipes](docs/backtest-and-shadow.gif)

### Paying suppliers, with a second person's approval

![The Payments tab: a $1,850 payment waits for a second person to approve it, above a list of paid and returned payments](docs/payments.png)

### Finding mistakes in the card network's daily file

![The Settlement tab: the network's total and ours differ, and each difference is listed with both amounts](docs/settlement.png)

## What it does

- **Approves or declines swipes** and always says why: frozen card, blocked merchant category, over the per-purchase or monthly limit, not enough money.
- **Holds:** an approved swipe sets the money aside. The final charge comes later and can include a tip (up to 20% more). Uncharged holds expire after 7 days.
- **Cancellations and refunds**, never more than was charged.
- **Velocity limits:** at most N swipes, or $X, in any rolling window ("3 swipes in 10 minutes", "$1,000 a day").
- **Catches card testing:** bursts of tiny swipes on one card freeze it; tiny swipes from many cards at one merchant get that merchant blocked. Alerts appear live, and one button plays an attack from a leaked batch of cards. [How it works](docs/risk-rules.md).
- **Safe rule changes:** every change is a numbered version and every decision says which version made it. Backtest a draft against the last 30 days, or run it in **shadow** on live swipes (it records what it would have done, deciding nothing), then make it live or roll back.
- **No double charges:** the card network can send the same swipe or charge twice; it's recorded once and gets the same answer.
- **No overspending under load:** simultaneous swipes can't spend the same money or squeeze past a monthly limit.
- **Survives outages (stand-in processing):** take the engine down and the card network keeps deciding with backup rules. Bring it back and the engine records every decision, says which ones it would have declined and why, and fronts the money when a company was short. [How it works](docs/stand-in.md).
- **Your phone is the card terminal:** scan the QR code on the dashboard, pick a card and a shop, tap Pay, and the receipt prints on the big screen.
- **AI copilot (optional):** write card rules in plain English and review the draft before saving, get any decline explained in plain words, and see which model answered and what it cost. Runs on the [LLM orchestration router](https://github.com/esha-gattineni/LLM-orchestration-router), which sends simple tasks to a cheaper model. [How it works](docs/ai-copilot.md).
- **Cards for AI agents:** issue a virtual card under a mandate a person wrote (purpose, budget, merchants, expiry, single use). The AI checks each purchase against the purpose, the engine's own rules still decide, and every charge is stamped with a hash of the mandate it was checked against. Purchases over a threshold **wait for a person to approve**, and an hourly limit stops a runaway agent. An **MCP server** lets an agent like Claude request a card, pay, and check on an approval.
- **Bank payments:** pay suppliers from the same balance. More than $1,000 to one supplier in a day needs a second person, splitting it into smaller payments doesn't get around that, and payments the bank sends back return the money. [How it works](docs/banking.md).
- **Disputes (chargebacks):** contest a charge and get a temporary credit straight away. The merchant has 30 days to answer; if the company wins the merchant pays, if it loses the credit is taken back.
- **Settlement checks:** compare the card network's daily file with our books line by line. Missing, unknown, doubled and wrong-amount lines are listed for a person to resolve.
- **Monthly statements:** every cent in and out with a running balance, spending by category, and a spreadsheet download, worked out from the ledger.
- **Live dashboard:** every swipe prints as a receipt; click one to see every rule that was checked. A money map shows coins moving between accounts as the ledger changes. Edit a card's rules and swipe again straight away. One button fires 1,000 swipes at once and then proves the books still balance.

## The hard problems, and how they're solved

| Problem | Solution |
|---|---|
| Rounding errors with money | Whole cents everywhere, never `double` ([`Money.java`](src/main/java/com/cardauth/engine/money/Money.java)) |
| A bug creating or destroying money | Postgres rejects any ledger transaction that doesn't sum to zero, any overdraft, and any edit to history |
| Two swipes spending the same last $40 | Row locks on the card and the company's account. Tested: 10 simultaneous $30 swipes on $40, exactly one approved |
| Deadlocks between swipes, charges and refunds | One fixed lock order everywhere. Tested: 80 concurrent operations on one company, zero deadlocks |
| The network sends the same message twice | Unique network ids; a repeat returns the original answer. Tested with both arriving at the same instant |
| A client retrying a top-up | `Idempotency-Key` header: same key, same response, money moved once |
| Explaining a decline | Every rule that ran is stored with the decision and shown on the receipt |
| Letting an AI agent spend money safely | The AI only judges intent, outside any lock, and fails closed; budget, merchant, limits and funds are still checked by plain rules; the mandate's hash is stored on every charge |
| Changing a rule without declining real people by mistake | Every change is a version; drafts run in shadow on live swipes or are backtested on history through the same pure rules function, before going live |
| Someone testing stolen card numbers | Tiny-swipe bursts per card and per merchant, checked before any card rule and skipped for normal amounts; the tested card is frozen, the merchant blocked |
| An agent spending a lot, or in a loop | Purchases over a threshold wait for a person, whose approval is one more rule check (claimed once, re-checked at swipe time); an hourly velocity limit on every agent card |
| One person sending company money to themselves | The database refuses to send a big payment unless someone other than its creator approved it. Tested: split payments sent at the same instant, and two approvals at once |
| Giving the same money back twice, as a refund and a dispute | Both take the same lock on the charge and count each other. Tested: at the same instant, exactly one succeeds |
| Our books and the network's file disagree | Match by id in one pass, check the file's own totals first so a half-received file is refused, and never fix anything automatically |
| The engine goes down | The network stands in; on recovery every decision is recorded once, compared with the engine's own rules, and any shortfall is fronted from an exposure account so the books stay exact |

Why each choice was made: [docs/decisions.md](docs/decisions.md) · Risk rules: [docs/risk-rules.md](docs/risk-rules.md) · Step-by-step money flows: [docs/authorize-flow.md](docs/authorize-flow.md) · API: [docs/api.md](docs/api.md)

## Tech stack

**API:** Java 21, Spring Boot 3.5, PostgreSQL 16, Flyway, plain SQL with `JdbcClient` (no ORM, so every lock is visible), Server-Sent Events
**Tests:** JUnit 5, Testcontainers (real Postgres), MockMvc, k6 load test
**Dashboard:** React, TypeScript, Vite, Tailwind CSS, Motion, Recharts
**Ops:** Docker, Docker Compose, GitHub Actions

## Run it locally

You need **Java 21**, **Docker** and, for the dashboard, **Node 20+**. You don't need Maven: `./mvnw` downloads it.

```bash
make run          # starts Postgres and the API on :8080 (tables and demo data are created on first start)
make dashboard    # in a second terminal: the dashboard on http://localhost:5173 (and on your Wi-Fi, for phones)
```

API docs: http://localhost:8080/swagger-ui.html

No `make`? Run `docker compose up -d`, then `./mvnw spring-boot:run`, and in another terminal `cd dashboard && npm install && npm run dev`.

### Try the API

```bash
# Swipe Maya's card (software only, $200 per purchase, $500 a month) at Figma
curl -s -X POST localhost:8080/network/authorizations -H 'Content-Type: application/json' -d '{
  "network_auth_id": "net_demo_1",
  "card_id": "d0000000-0000-0000-0000-000000000001",
  "amount_minor": 4900, "currency": "USD",
  "merchant": {"name": "Figma", "mcc": "5817", "country": "US"}}'
# → {"authorization_id":"...","approved":true,"available_after_minor":995100,"decision_ms":3.4}

# Same card at a bar: declined, and the response says why
# (change network_auth_id and set "mcc": "5813")
```

## A 2-minute demo

1. Open the dashboard. Click **Swipe this card** a few times: receipts print, coins move on the money map.
2. Click **Edit rules**, set a $20 per-purchase limit, swipe again: declined, and the receipt says why.
3. Hand someone your phone, or theirs: scan the QR code and pay. Their receipt prints with "Tapped on a phone".
4. Click **Send it twice at once**: one answer, one hold.
5. Press **O** to take the engine down. Swipe the frozen card and Tiny Coffee: the network approves them anyway.
6. Press **O** again. The catch-up report shows what the engine would have declined and how much the bank fronted.
7. Press **T**: 1,000 swipes at once, and the books still balance to the cent.

8. With the copilot running: open **Edit rules**, type "up to $300 a month on software, weekdays only", and click **Draft rules with AI**. The draft fills the form, and "weekdays only" is flagged as something the engine can't enforce.
9. Under **AI agent cards**, issue the Design bot a card and click **Pay**: approved. Click **Try an off-mandate buy** (a Figma gift card, right merchant, right price) and pay: declined, with the AI's reason on the receipt.
10. Pay $18 with the Design bot (it asks you above $15): the purchase waits at the top of the panel. Click **Approve** and the receipt says who approved it.
11. Click **Simulate a card-testing attack**: a leaked batch of cards is probed with tiny swipes. The merchant gets blocked, the hammered card frozen, and both alerts appear.
12. Select Leo's card, click **Edit rules**, set a $40 per-purchase limit and click **Backtest 30 days**: it lists the swipes those rules would have declined. Click **Run in shadow**, swipe a few times, and the shadow box counts the disagreements. Click **Make it live**.

13. Open **Payments** (or press **2**), add the example suppliers and pay $2,400: it waits. Try approving it yourself, then switch to Leo and approve.
14. Open **Disputes** and dispute a charge: the money is back at once. Click **Merchant answers**, then decide who wins.
15. Open **Settlement** and click **Get today's file, with mistakes**: each planted mistake is found.
16. Open **Statements**: everything you just did is there, and it adds up to the cent.

Press **?** on the dashboard for all keyboard shortcuts.

## Tests

```bash
make test       # every Java test, against a throwaway Postgres in Docker
make loadtest   # k6: realistic swipes at a running API, target p99 < 50 ms
```

What's covered: every decline reason, velocity windows (count and amount), card testing per card and per merchant (and that normal amounts never trip it), rule versions and rollback, shadow mode and promotion, backtests (pure replay tests plus the API), agent approvals (exactly once, no side door, decline, runaway limit), every agent-mandate rule (pure unit tests, plus API tests against a fake copilot, including the copilot failing), duplicate and simultaneous swipes, monthly limits under concurrency, captures with tips, partial captures, reversals, refunds, hold expiry, idempotent top-ups, the database's own money rules, a 300-swipe stress test that checks the books afterwards, bank payments (approval, splitting, returns, retries), disputes (won, lost, already spent, silent merchant, racing a refund), settlement matching and broken files, statements, and the full outage cycle: stand-in decisions, catch-up, fronted money through cancels, charges and expiry, and the phone terminal.

## Demo data

Loaded automatically into an empty database:

| Card | Company | Rules |
|---|---|---|
| Maya `4242` | Acme Robotics ($10,000) | Software only, $200 per purchase, $500 a month |
| Leo `1881` | Acme Robotics | Travel and meals, $2,000 a month, at most $1,000 in any 24 hours, no bars or gambling |
| Old Contractor `0007` | Acme Robotics | Frozen |
| Sam `5150` | Tiny Coffee Co ($40) | No gambling; the company only has $40 |

## Project structure

```
src/main/java/com/cardauth/engine/
  risk/            card-testing detector and alerts
  rules/           backtest replay, shadow reports, rule versions API
  copilot/         client for the AI copilot (LLM orchestration router): rule drafts, explanations
  agent/           agent cards, mandates, approvals and the agent purchase API
  authorization/   approve/decline (AuthorizationService, AuthorizationRules),
                   captures, reversals, refunds (ClearingService), hold expiry job,
                   recording stand-in decisions (recordAdvice)
  network/         the card network's side: stand-in rules, advice queue, catch-up report
  terminal/        phone-as-card-terminal API
  ledger/          double-entry ledger: the only way money moves
  card/            cards and spending rules
  company/         companies and top-ups
  payments/        suppliers and bank payments, two-person approval
  disputes/        contested charges and temporary credits
  settlement/      the network's daily file, compared with our books
  statements/      monthly statements, read from the ledger
  simulator/       fake card network, stress test, demo data
  events/          live event stream for the dashboard
  idempotency/     safe retries
  money/           Money type (cents, no floats)
src/main/resources/db/migration/   schema, ledger rules and triggers (Flyway)
dashboard/                         React dashboard, and the phone pay page at /pay
mcp-server/                        MCP server so AI agents can request and use agent cards
docs/                              decisions, money flows, API, deploy guide
```

## Deploy

API on Railway (or any Docker host), dashboard on Vercel. Step by step: [docs/DEPLOY.md](docs/DEPLOY.md).
