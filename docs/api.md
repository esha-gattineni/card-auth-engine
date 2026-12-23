# API

All amounts are **integer cents** (`amount_minor`): `$12.50` is `1250`. JSON is snake_case. IDs are UUIDs unless noted.

Errors always look like this, with a matching HTTP status:

```json
{ "error": { "code": "over_capture_limit", "message": "Capture would exceed 120% of the authorized amount (max USD 60.00 in total)" } }
```

Clickable docs generated from the code: `GET /swagger-ui.html`.

---

## Companies

### `POST /companies`
```json
{ "name": "Acme Robotics" }
```
→ `201` `{ "id": "...", "name": "Acme Robotics", "created_at": "2026-12-15T18:30:00Z" }`
Creates the company plus its `available` and `held` ledger accounts.

### `GET /companies`
All companies with their balances: `[{ "id", "name", "available_minor", "held_minor", "currency", "created_at" }]`

### `POST /companies/{id}/fund`
```json
{ "amount_minor": 500000 }
```
→ `200` `{ "available_minor": 1500000, "held_minor": 0, "currency": "USD" }`

Send an `Idempotency-Key` header to make retries safe. The same key returns the same response and moves the money once. The same key with a different body gets `422 idempotency_key_reused`. `amount_minor` must be 1 to 1,000,000,000 ($10M).

### `GET /companies/{id}/balance`
→ `200` `{ "available_minor": 995000, "held_minor": 5000, "currency": "USD" }`

## Cards

### `POST /cards`
```json
{ "company_id": "...", "cardholder_name": "Maya Chen", "last4": "4242" }
```
→ `201` the card. `last4` is optional; random digits are used if you leave it out. Full card numbers are never stored.

### `GET /cards/{id}` and `GET /companies/{id}/cards`
```json
{
  "id": "...", "company_id": "...", "cardholder_name": "Maya Chen", "last4": "4242",
  "status": "active",
  "controls": { "per_txn_limit_minor": 20000, "monthly_limit_minor": 50000, "allowed_mccs": ["5734", "5817"] },
  "spent_this_month_minor": 31240,
  "created_at": "..."
}
```

### `PATCH /cards/{id}`
```json
{ "status": "frozen" }
```
`active`, `frozen` or `closed`. Closing is permanent: reopening a closed card is `409 card_closed`.

### `PUT /cards/{id}/controls`
```json
{ "per_txn_limit_minor": 20000, "monthly_limit_minor": 50000, "allowed_mccs": ["5734", "5817"], "blocked_mccs": null,
  "velocity": [{ "window_minutes": 10, "max_count": 3 }, { "window_minutes": 1440, "max_amount_minor": 100000 }] }
```
Replaces all of the card's rules. Leave a field out (or send `null`) for "no rule of this type". Merchant category codes must be 4 digits.

`velocity` is up to 5 rolling-window limits on **approved** swipes: `window_minutes` (1 to 43,200), and `max_count`, `max_amount_minor` or both. A swipe is declined with `velocity_limit` if it would make the count, or the total, pass the limit in the last `window_minutes`.

Every save is a new numbered version of the card's rules. The card shows `controls_version`, and every authorization is stamped with the version that decided it. See [risk-rules.md](risk-rules.md).

## Rule versions, shadow mode and backtests

| Endpoint | What it does |
|---|---|
| `GET /cards/{id}/controls/versions` | Every version of the card's rules, newest first: `version`, `kind` (`live` or `shadow`), `controls`, `note`, `created_at`. Append-only |
| `POST /cards/{id}/controls/versions/{version}/rollback` | Puts an earlier version's rules back, as a new version |
| `POST /cards/{id}/backtest` `{ "controls": {...}, "days": 30 }` | Replays the card's last `days` (1 to 90) of engine-decided swipes against draft `controls`. **Changes nothing.** Returns `swipes`, `current` and `draft` totals, `newly_declined(_minor)`, `newly_approved(_minor)`, `draft_declines_by_reason`, up to 100 `changes`, and the `assumptions` the replay makes |
| `PUT /cards/{id}/shadow-controls` (body: controls) | Starts shadow mode: the draft is checked on every live swipe and its answer stored, but it decides nothing. Replaces any running draft. The card shows `shadow: { controls, version, started_at }` |
| `GET /cards/{id}/shadow-report` | Since the draft started: `swipes`, `agreed`, `would_decline(_minor)` (sales it would have lost), `would_approve(_minor)` (risk it would have let in), `draft_declines_by_reason`, the 50 newest `changes`. `404 no_shadow_rules` if none is running |
| `POST /cards/{id}/shadow-controls/promote` | Makes the draft live, as a new version. `409 no_shadow_rules` if none is running |
| `DELETE /cards/{id}/shadow-controls` | Stops shadow mode. Live rules are untouched |

`GET /authorizations/{id}` shows `controls_version` and, when a draft was running, `shadow_version`, `shadow_approved` and `shadow_decline_reason`.

## Fraud: card testing

| Endpoint | What it does |
|---|---|
| `GET /risk/alerts?company_id=&limit=50` | Card-testing alerts, newest first: `kind` (`card_testing_card` or `card_testing_merchant`), card, merchant, `detail`, `action` (`card_frozen` or `merchant_blocked`). With `company_id`: that company's alerts plus merchant-wide ones |
| `POST /simulator/card-testing-attack` | Plays an attack from a leaked batch of 7 cards (see [risk-rules.md](risk-rules.md)) and returns what got through and what was caught |

Alerts are also pushed on `/events` as `risk_alert`.

## Network endpoints (called by the card network)

### `POST /network/authorizations` (the hot path)
```json
{
  "network_auth_id": "net_8f2a91",
  "card_id": "d0000000-0000-0000-0000-000000000001",
  "amount_minor": 4900,
  "currency": "USD",
  "merchant": { "name": "Figma", "mcc": "5817", "country": "US" }
}
```
→ always `200` for a decision. A decline is a normal answer, not an error.
```json
{
  "authorization_id": "...",
  "approved": false,
  "decline_reason": "over_monthly_limit",
  "available_after_minor": 995000,
  "decision_ms": 3.42
}
```
Sending the same `network_auth_id` again returns exactly the same body and places no second hold. An unknown card is `404 card_not_found`.

Decline reasons, in the order they're checked: `card_frozen`, `card_closed`, `currency_not_supported`, `suspected_card_testing`, `outside_agent_mandate` (agent cards: mandate, AI check, approval), `merchant_category_blocked`, `over_transaction_limit`, `over_monthly_limit`, `velocity_limit`, `outside_agent_mandate` (agent budget), `insufficient_funds`.

### `POST /network/authorizations/{id}/captures`
```json
{ "network_capture_id": "cap_77a1", "amount_minor": 5880, "is_final": true }
```
→ `201`
```json
{ "id": "...", "authorization_id": "...", "amount_minor": 5880, "status": "captured",
  "held_minor": 0, "captured_minor": 5880, "refunded_minor": 0 }
```
The final charge. Can be lower than the hold, or up to 20% higher in total (tips). `is_final` defaults to `true`; when true, any leftover hold is released. Errors: `409 authorization_not_capturable` (declined, reversed, expired or already captured), `422 over_capture_limit`, `422 insufficient_funds` (a tip larger than what's left). Same `network_capture_id` again = same response, charged once.

### `POST /network/authorizations/{id}/reversals`
No body. The merchant cancels before charging; whatever is still held is released. Safe to repeat. Reversing a declined swipe is `409 authorization_declined`.

### `POST /network/authorizations/{id}/refunds`
```json
{ "network_refund_id": "ref_12c9", "amount_minor": 2000 }
```
→ `201`, same shape as a capture. Total refunds can't exceed what was captured (`422 refund_exceeds_captured`). Idempotent on `network_refund_id`.

## Dashboard

### `GET /authorizations?card_id=&company_id=&limit=50`
Recent swipes, newest first (limit 1 to 500), including `rules_evaluated`: every rule that was checked, whether it passed, and why.

### `GET /authorizations/{id}`
One swipe, same shape.

### `GET /events` (Server-Sent Events)
One event per decision, duplicate, capture, reversal, refund and hold expiry. Event names: `authorization`, `duplicate`, `capture`, `reversal`, `refund`, `expiry`, plus `stand_in` (the network decided while the engine was down), `advice` (the engine caught up on one), `funding`, `engine` (status changed) and `reconciliation` (catch-up report).
```
event: authorization
data: {"kind":"authorization","authorization_id":"...","card_last4":"4242","merchant_name":"Figma","amount_minor":4900,"approved":true,"decision_ms":2.8, ...}
```

### `GET /ledger/health`
`{ "balanced": true, "no_overdrafts": true, "cached_balances_match": true, "transactions": 1820, "healthy": true }`

## Simulator (demo controls)

| Endpoint | What it does |
|---|---|
| `POST /simulator/swipes` `{ "card_id": "..." }` | One realistic swipe (random card if left out). A few seconds later the fake network charges it (often with a tip), cancels it, or leaves it to expire. |
| `POST /simulator/double-swipes` `{ "card_id": "..." }` | The same swipe sent twice at the same instant. Returns both answers and how many authorizations were recorded (should be 1). |
| `POST /simulator/stress` `{ "count": 1000, "concurrency": 16 }` | Fires `count` swipes from `concurrency` threads across every card, ~5% duplicates, then checks the books. Max 2,000. |
| `GET` / `PUT /simulator/auto` `{ "enabled": true }` | Background swipes every 1.5 s, so the dashboard is never idle. |

## Outage demo (stand-in processing)

### `GET /engine/status`
```json
{ "online": false, "offline_since": "...", "queued_advices": 3,
  "stand_in_limit_minor": 15000, "stand_in_blocked_mccs": ["7995"], "last_reconciliation": { ... } }
```

### `PUT /engine/status`
`{ "online": false }` takes the engine down: `POST /network/authorizations` then returns `503 issuer_unavailable`, and the simulator, phone terminal and background traffic fall back to the network's stand-in rules.
`{ "online": true }` brings it back, syncs every queued decision, and returns the status with the catch-up report in `last_reconciliation`:
```json
{ "synced": 7, "approved_by_network": 5, "declined_by_network": 2, "engine_agreed": 4,
  "engine_would_have_declined": 2, "engine_would_have_approved": 1, "fronted_minor": 8000,
  "would_have_declined_for": { "insufficient_funds": 1, "card_frozen": 1 },
  "mismatches": [ { "merchant_name": "Nopa", "amount_minor": 10000, "network_approved": true,
                    "engine_would_approve": false, "engine_decline_reason": "insufficient_funds",
                    "uncovered_minor": 6000, ... } ] }
```
Stand-in authorizations show `"decided_by": "network_stand_in"`, `engine_would_approve`, `engine_decline_reason` and `uncovered_minor` in `GET /authorizations`.

## Phone terminal

| Endpoint | What it does |
|---|---|
| `GET /terminal/cards` | Every card, for the phone's card picker |
| `GET /terminal/address` | This computer's Wi-Fi addresses, so the dashboard's QR code works from a phone |
| `POST /terminal/payments` `{ "card_id", "amount_minor", "merchant": { "name", "mcc" } }` | Pays like a real swipe (max $1,000). Returns `approved`, `decided_by` (`issuer` or `network_stand_in`), `decline_reason`, `decision_ms` |

## Ledger totals

### `GET /ledger/accounts`
For the money-flow map: `{ "funding_source_minor", "companies_available_minor", "companies_held_minor", "network_settlement_minor", "stand_in_exposure_minor" }`.

Also `payments_in_transit_minor`, `external_bank_minor` and `dispute_credits_minor` (negative: credits the bank is fronting).

## Bank payments

| Endpoint | What it does |
|---|---|
| `POST /companies/{id}/payees` `{ "name", "routing_number", "account_number" }` | Adds a supplier. Only the last 4 digits of the account are kept. `400 invalid_routing_number` if the checksum fails |
| `GET /companies/{id}/payees` | A company's suppliers |
| `POST /companies/{id}/bank-payments` `{ "payee_id", "amount_minor", "memo", "created_by" }` | Pays a supplier. Send an `Idempotency-Key` header to make retries safe. `status` is `processing`, or `pending_approval` when a second person is needed |
| `GET /companies/{id}/bank-payments` | `approval_above_minor` and the `payments`, waiting ones first |
| `GET /bank-payments/{id}` | One payment |
| `POST /bank-payments/{id}/approve` `{ "by" }` | Sends it. `403 same_person` for its creator, `409 payment_not_pending`, `422 insufficient_funds` |
| `POST /bank-payments/{id}/reject` `{ "by" }` | Rejects it. No money moves |
| `POST /network/bank-payments/{id}/returns` `{ "code": "R03" }` | The bank sends it back. Safe to repeat |

## Disputes

| Endpoint | What it does |
|---|---|
| `GET /companies/{id}/disputable-charges` | Recent charges with something left to dispute |
| `POST /authorizations/{id}/disputes` `{ "reason", "amount_minor", "note" }` | Opens a dispute and gives a temporary credit. `reason`: `fraud` (also freezes the card), `duplicate`, `not_received`, `not_as_described`, `wrong_amount`. Leave out `amount_minor` for the whole charge |
| `GET /companies/{id}/disputes`, `GET /disputes/{id}` | Disputes, open ones first |
| `POST /network/disputes/{id}/evidence` `{ "evidence" }` | The merchant's answer |
| `POST /network/disputes/{id}/decision` `{ "outcome": "won" \| "lost" }` | The network's ruling, from the company's side |

A refund that would overlap a disputed amount returns `409 charge_disputed`.

## Settlement

| Endpoint | What it does |
|---|---|
| `POST /settlement/files` (body: the file, `Content-Type: text/csv`) | Compares a file with our books. The same file again returns the first result. `400 invalid_settlement_file` if it's broken or cut short |
| `GET /settlement/runs`, `GET /settlement/runs/{id}` | Earlier results; one result with its `breaks` |
| `POST /settlement/breaks/{id}/resolve` `{ "by", "resolution" }` | Explains a difference |
| `GET /simulator/settlement-file?date=2026-01-31&with_mistakes=true` | Demo: the file the network would send |

## Statements

| Endpoint | What it does |
|---|---|
| `GET /companies/{id}/statement?month=2026-01` | Opening and closing balance, money in and out, card spend by category, and the newest 500 lines. This month if left out |
| `GET /companies/{id}/statement.csv?month=2026-01` | Every line, as a download |

Bank payments and disputes are pushed on `/events` as `bank_payment` and `dispute`.

## Health

### `GET /actuator/health`
→ `200` `{ "status": "UP" }` (includes a database check)

## AI copilot and agent cards

All of these need the copilot to be configured (see [ai-copilot.md](ai-copilot.md)). Without it, the copilot endpoints return `503 copilot_disabled` and agent purchases that need an AI check are declined.

Every copilot answer also carries `model_used`, `fallback_used`, `routing` (`model_selected`, `complexity_score`, `reason`) and `usage` (`cost_usd`, `latency_ms`). Errors: `503 copilot_unavailable` (no model, or unreachable), `504 copilot_timeout`, `502 copilot_failed` (the model's answer was invalid, for example a draft the engine's `CardControls` rejects).

| Endpoint | What it does |
|---|---|
| `GET /copilot` | `{ "enabled": true }` when `COPILOT_URL` is set |
| `POST /cards/{id}/controls/draft` `{ "text" }` | A controls draft from plain English. **Not saved.** Returns `controls`, `summary`, `unsupported` (what the engine can't enforce), `assumptions` |
| `POST /authorizations/{id}/explanation` `{ "audience": "cardholder" \| "admin" }` | `headline`, `explanation`, `next_steps`, from the rules the engine checked |
| `POST /agent-cards` | Issue an agent card. Body: `company_id`, `agent_name`, `purpose`, and optional `budget_minor`, `max_amount_minor`, `allowed_merchants`, `allowed_mccs`, `expires_in_hours` (max 2160), `single_use`, `require_intent_check` (default true), `approval_above_minor` (purchases above it wait for a person), `max_purchases_per_hour` (default 20, max 1000). Returns `{ "card": {...}, "mandate": { ..., "mandate_hash" }, "spent_minor", "remaining_budget_minor" }` |
| `GET /agent-cards/{id}` | The card, its mandate, what it has spent and how much budget is left |
| `GET /companies/{id}/agent-cards` | A company's agent cards |
| `POST /agent-cards/{id}/purchases` `{ "merchant": { "name", "mcc", "country" }, "amount_minor", "description" }` | The agent pays. Returns `approved`, `decline_reason`, `authorization_id`, `intent_verdict` (`consistent`, `inconsistent`, `unclear`, `unavailable`, `not_required`), `intent_reason`, `model_used`, `mandate_hash` |
| `GET /agent-cards/{id}/intents` | Every purchase the agent tried, newest first, with the verdict and the authorization it led to |
| `GET /companies/{id}/agent-approvals?status=pending` | Purchases waiting for a person (or any `status`: `pending`, `approving`, `approved`, `declined`, `expired`) |
| `GET /agent-approvals/{id}` | One approval, and once swiped, `authorization_id`, `swipe_approved`, `swipe_decline_reason` |
| `POST /agent-approvals/{id}/approve` `{ "by": "Esha" }` | Approves and swipes it now, through every rule. Returns the same body as a purchase. `409 approval_not_pending` if already decided or expired (after 24 hours) |
| `POST /agent-approvals/{id}/decline` `{ "by": "Esha" }` | Declines it. Nothing is swiped |

A purchase over `approval_above_minor` returns `"status": "pending_approval"` and an `approval_id` instead of a decision, unless the AI check already said no, in which case it's declined straight away. Every purchase result has `status`: `approved`, `declined` or `pending_approval`. Approvals are pushed on `/events` as `agent_approval`.

A new decline reason, `outside_agent_mandate`, covers every agent rule: expired mandate, single use already spent, merchant not allowed, no or negative AI verdict, and total budget. The receipt's `rules_evaluated` says which one (`agent_mandate_active`, `agent_single_use`, `agent_merchant_allowed`, `agent_intent`, `agent_human_approval`, `agent_budget`).
