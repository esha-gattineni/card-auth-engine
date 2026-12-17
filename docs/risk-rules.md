# Risk rules: velocity, card testing, and safe rule changes

Three things risk teams at card issuers ask for, built on the same engine:

1. **Velocity limits**: at most N swipes, or $X, in any rolling window.
2. **Card-testing detection**: spot someone checking stolen card numbers with tiny purchases, and stop it.
3. **Safe rule changes**: every change is a version, a draft can run in shadow on live traffic, and a backtest replays history before anything goes live.

## Why these

- Fraud and disputes are the largest or second-largest platform cost for 42% of US issuers ([PYMNTS, 2026](https://pymnts.com/cybersecurity/fraud-prevention/2026/fraud-and-disputes-rank-as-a-top-cost-for-42-of-issuers)).
- Card testing (enumeration) is over $1B a year and 8.7% of global fraud, up from 6% in 2022; about 31% of attempts use $0 authorizations ([Visa](https://corporate.visa.com/en/sites/visa-perspectives/security-trust/what-does-enumeration-mean-fraud.html)).
- Issuer platforms now sell rule tooling, not just rules: velocity over rolling windows, shadow mode, backtesting ([Lithic](https://docs.lithic.com/docs/about-authorization-intelligence)).

## 1. Velocity limits

Part of a card's rules (`velocity` in `PUT /cards/{id}/controls`), up to 5 per card:

```json
"velocity": [
  { "window_minutes": 10,   "max_count": 3 },
  { "window_minutes": 1440, "max_amount_minor": 100000 }
]
```

- Counts **approved** swipes in the last `window_minutes` on this card. A declined swipe never uses up the limit, so a burst of declines can't lock out the cardholder.
- The rule runs after the per-purchase and monthly limits and before the funds check, so a swipe that fails a cheaper rule never runs the window queries. One indexed query per window, under the card's row lock, so two simultaneous swipes can't both squeeze in.
- Agent cards get one by default: **20 purchases an hour** (`max_purchases_per_hour`). It stops an agent stuck in a loop long before the budget runs out.
- The demo's Leo card has "at most $1,000 in any 24 hours".

## 2. Card testing

Someone with a list of stolen card numbers checks which ones work with tiny purchases, often at a small online shop or a donation page, then spends big on the good ones. The engine looks at **tiny swipes only** (at or under `CARD_TESTING_SMALL_AMOUNT_MINOR`, default $2.00) over the last `CARD_TESTING_WINDOW_MINUTES` (default 10), counting declined attempts too:

| Pattern | Threshold (default) | What the engine does |
|---|---|---|
| One card, many tiny swipes | 5 tiny swipes, or tiny swipes at 3 different merchants | Declines with `suspected_card_testing`, **freezes the card**, raises a `card_testing_card` alert |
| One merchant, many cards | Tiny swipes from 5 different cards | Declines tiny swipes at that merchant for the rest of the window (normal-sized purchases still work), raises one `card_testing_merchant` alert |

- Swipes over the threshold never run the detector's queries, so normal traffic pays nothing.
- The check runs right after the card and currency checks, before any of the card's own rules: a tester probing a card with a strict category list is still caught.
- The cardholders of a tested merchant aren't frozen: they're victims, and their next real purchase should work.
- Alerts are stored in `risk_alerts`, listed at `GET /risk/alerts`, and pushed to the dashboard live.

**Try it:** on the dashboard, click **Simulate a card-testing attack** (or `POST /simulator/card-testing-attack`). A leaked batch of 7 cards at "Northwind Labs" makes one tiny swipe each at a donation page, then the fraudster hammers one card at six shops. The first four get through, the merchant is flagged on the fifth card, and the hammered card is frozen on its third tiny swipe.

Known gaps: thresholds are global, not per company; the merchant count reads committed swipes, so two cards tested at the very same millisecond may let one extra swipe through; $0 account-verification requests aren't modelled (the API requires a positive amount).

## 3. Safe rule changes

A bad rule declines real people the moment it's saved. So:

### Versions

Every save of a card's rules is a numbered version in `card_control_versions` (append-only, like the ledger). Every authorization stores `controls_version`, so for any decision you can say exactly which rules made it. `POST /cards/{id}/controls/versions/{n}/rollback` puts an old version back, as a new version.

### Backtest: "what if these rules had been live?"

`POST /cards/{id}/backtest { "controls": {...}, "days": 30 }` replays the card's history against a draft and reports what would have changed. It changes nothing.

The replay is stateful: a swipe the draft declines doesn't count towards later monthly or velocity totals, and one it approves does, exactly as if the draft had been live. History just before the window seeds those totals. What the draft can't change is kept:

- Declines unrelated to the card's rules (frozen card, card testing, agent mandate, unsupported currency) stay declined.
- A swipe declined for insufficient funds stays declined; every other swipe is assumed to have had the funds. The company's balance at the time depended on every card's swipes, not just this one.

The logic is a pure function ([`Backtester`](../src/main/java/com/cardauth/engine/rules/Backtester.java)) over the same [`AuthorizationRules`](../src/main/java/com/cardauth/engine/authorization/AuthorizationRules.java) the live path uses, so a backtest can't drift from what the engine would really do.

### Shadow mode: "what would it do on today's traffic?"

`PUT /cards/{id}/shadow-controls` starts a draft in shadow. On every live swipe the engine runs the draft too, in the same transaction, with the same inputs (shared lookups, so no extra queries for spend or velocity), and stores `shadow_approved` and `shadow_decline_reason` on the authorization. The live rules still decide.

`GET /cards/{id}/shadow-report` compares them: how many swipes the draft would have declined (sales lost) and approved (risk let in). `POST .../promote` makes the draft live as a new version; `DELETE` stops it.

This reuses the idea behind [stand-in reconciliation](stand-in.md): run the engine's rules on a swipe that was decided some other way, and record whether they agree.

**Try it:** select a card, click **Edit rules**, lower a limit, and click **Backtest 30 days**. Then **Run in shadow**, swipe a few times, and watch the shadow box count disagreements. Open a receipt to see "Shadow draft v5 would have declined". Click **Make it live** when you're happy.
