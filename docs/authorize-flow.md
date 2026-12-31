# How each money flow works

The steps behind each payment, in plain language. Each flow is **one database transaction**: either everything happens or nothing does.

Lock order is always **card → company available account → authorization**. Always locking in the same order means two requests can never deadlock each other.

---

## 1. Authorize a swipe (the hot path, target: p99 < 50 ms)

```
start timer

# Fast path for duplicate swipes (no lock needed)
existing = SELECT * FROM authorizations WHERE network_auth_id = $id
if existing:
  if card, amount, currency or merchant differ:  # not a retry: the id was reused
    save alert, return 409 network_id_reused
  return existing decision                       # same answer, no new hold

BEGIN
  card = SELECT cards.*, card_controls.*
           FROM cards JOIN card_controls ON ...
          WHERE cards.id = $card_id
          FOR UPDATE OF cards                    # one swipe per card at a time
  if no card: ROLLBACK, return 404

  # Re-check after the lock: the twin of this swipe may have just finished
  existing = SELECT ... WHERE network_auth_id = $id
  if existing: ROLLBACK, then same comparison as above

  rules = []                                     # saved to rules_evaluated
  check card.status == active        else decline card_frozen / card_closed
  check currency is supported        else decline currency_not_supported
  if amount is tiny:
    check no burst of tiny swipes    else decline suspected_card_testing
  check mcc not in blocked_mccs      else decline merchant_category_blocked
  check allowed_mccs empty or has mcc else decline merchant_category_blocked
  check amount <= per_txn_limit      else decline over_transaction_limit
  spent = SELECT spent_minor FROM card_spend_this_month WHERE card_id = $card_id
  check spent + amount <= monthly_limit else decline over_monthly_limit
  check each velocity window         else decline velocity_limit

  available = SELECT balance_minor FROM accounts
               WHERE company_id = card.company_id AND kind = 'company_available'
               FOR UPDATE                        # one spend per company at a time
  check amount <= available          else decline insufficient_funds

  if approved:
    txn = INSERT ledger_transactions (kind = 'auth_hold', reference_id = auth_id)
    INSERT ledger_entries:  available  -amount
                            held       +amount
    INSERT authorizations (approved = true, status = 'approved',
                           held_minor = amount,
                           expires_at = now() + HOLD_EXPIRY_DAYS)
  else:
    INSERT authorizations (approved = false, status = 'declined',
                           decline_reason = first failed rule)

  save rules + elapsed ms on the authorization
COMMIT
return { approved, authorization_id, decline_reason, available_after, decision_ms }
```

Stop at the **first** failed rule but still record which rules ran. The dashboard's "why was this declined?" view uses that.

## 2. Final charge (capture)

The network sends the final amount later. It can be lower (partial shipment) or higher (tip).

```
existing = SELECT * FROM captures WHERE network_capture_id = $id
if existing: return it                           # idempotent

BEGIN
  auth = SELECT * FROM authorizations WHERE id = $auth_id FOR UPDATE
  require auth.status in (approved, partially_captured)
  max_total = auth.amount_minor * (100 + OVERCAPTURE_PERCENT) / 100   # integer math
  require auth.captured_minor + amount <= max_total   else 422 over_capture_limit

  from_hold = min(amount, auth.held_minor)
  extra     = amount - from_hold                 # e.g. the tip above the hold

  txn = INSERT ledger_transactions (kind = 'capture')
  INSERT ledger_entries:  held        -from_hold
                          available   -extra        (only if extra > 0)
                          settlement  +amount

  if is_final and auth.held_minor - from_hold > 0:
    release the leftover hold (held -> available) in the same transaction

  UPDATE authorizations SET held_minor, captured_minor,
         status = 'captured' if nothing left held else 'partially_captured'
  INSERT captures (...)
COMMIT
```

A real card issuer must pay a valid capture even if the company has no money left. Here, the `no_overdraft` rule makes it fail instead.

## 3. Cancel before charging (reversal)

```
BEGIN
  auth = SELECT ... FOR UPDATE
  if auth.held_minor > 0:
    ledger txn 'hold_release':  held -held_minor, available +held_minor
  status = 'reversed' if captured_minor == 0 else 'captured'
  held_minor = 0
COMMIT
```

Reversing an already reversed authorization returns the same result (idempotent).

## 4. Hold expiry (background job, every minute)

```
loop:
  BEGIN
    auths = SELECT * FROM authorizations
             WHERE status IN ('approved', 'partially_captured')
               AND expires_at < now()
             ORDER BY expires_at
             LIMIT 100
             FOR UPDATE SKIP LOCKED              # safe to run several workers
    for each: release held_minor (held -> available),
              status = 'expired' if captured_minor == 0 else 'captured'
  COMMIT
  stop when a batch comes back empty
```

## 5. Refund

```
existing = SELECT * FROM refunds WHERE network_refund_id = $id
if existing: return it

BEGIN
  auth = SELECT ... FOR UPDATE
  require auth.refunded_minor + amount <= auth.captured_minor
  ledger txn 'refund':  settlement -amount, available +amount
  UPDATE authorizations SET refunded_minor = refunded_minor + amount
  INSERT refunds (...)
COMMIT
```

Refunds return money to the company but **don't** restore the card's monthly limit. See [decisions.md](decisions.md), number 10.
