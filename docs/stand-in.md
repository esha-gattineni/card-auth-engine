# When the engine goes down: stand-in processing

## The real-world problem

A card swipe can't wait. If the bank's authorization engine doesn't answer within a couple of seconds, the shopper is stuck at the till. So card networks like Visa and Mastercard have a fallback: when an issuer stops answering, the **network decides for it** using a small set of backup rules the issuer agreed in advance. This is called **stand-in processing** (Visa calls it STIP).

Afterwards, the network sends the issuer every decision it made, as an **advice** (an ISO 8583 "0120" message). The issuer can't undo them. An approval is an approval: the merchant has handed over the goods.

That creates three hard problems:

1. **The network is blind.** It doesn't know the card was frozen, that the monthly limit was used up, or that the company has $40 left. Some stand-in approvals are ones the issuer would have declined.
2. **The money must still add up.** If the company only had $40 and the network approved $100, someone has to cover the $60. That's the issuer's risk ("exposure").
3. **Catching up must be safe.** Advices can arrive twice, or arrive while new swipes are already flowing again.

An advice whose payment ID already belongs to a *different* payment can't be recorded. It counts as `failed` in the report and raises an `advice_not_recorded` alert, because the merchant already has the network's answer and a person has to sort it out.

## How this project does it

| Step | What happens | Where |
|---|---|---|
| Engine goes down | Real-time decisions return `503 issuer_unavailable` | `EngineAvailability` |
| Network stands in | Approves up to $150, never gambling, USD only. Answers the merchant instantly and queues the decision | `StandInRules`, `CardNetworkGateway` |
| Engine comes back | The network sends every queued decision as an advice | `CardNetworkGateway.bringEngineBack` |
| Engine records it | Runs its own rules to say whether it agrees, then honours the network's answer | `AuthorizationService.recordAdvice` |
| Company is short | Hold the full amount: what the company has comes from its balance, the rest is **fronted** from a `stand_in_exposure` system account | `MoneyMovements.standInHold` |
| Hold released later | Fronted money goes back to the exposure account **first**, then the rest to the company | `MoneyMovements.releaseHold(…, toExposure, …)` |
| Hold charged | The charge uses up fronted money first; what stays negative in exposure is what the company owes the bank | `ClearingService.capture` |
| Report | Agreed, would-have-declined (with reasons), would-have-approved (lost sales), total fronted | `Reconciliation` |

The books stay exact the whole time: every one of those steps is a balanced double-entry transaction, and the exposure account's balance is exactly how much the bank has fronted.

## If the server crashes during an outage

Each stand-in decision is saved in `stand_in_advices` **before** the merchant gets the answer. It stays `pending` until the engine has recorded it.

- **Restart during the outage:** on startup the engine catches up on everything still pending.
- **Crash halfway through catching up:** the rest is still pending, so the next run picks it up. If one was recorded but not ticked off yet, it's sent again and the engine returns the same result without holding the money twice.
- **A temporary error:** it stays pending and is retried every 30 seconds.
- **The engine can't accept it** (for example, the payment ID belongs to a different payment): it's marked `failed` with the reason, for a person to review.

## Worked example

Tiny Coffee Co has **$40**. The engine is down. Sam swipes **$100** at a restaurant.

- The network approves it (under $150).
- The engine comes back and records the advice. Its own rules say *insufficient funds*, so the report shows a disagreement.
- Ledger entries: company available −$40, stand-in exposure −$60, company held +$100.
- If the restaurant cancels: held −$100, exposure +$60, available +$40. Everyone is back where they started.
- If the restaurant charges: held −$100, settlement +$100. Exposure stays at −$60, money the company now owes the bank.

## Try it

On the dashboard, click **Engine online: take it down** (or press `O`), swipe a few cards (try the frozen one, and Tiny Coffee), then bring it back. The catch-up report prints at the top.

## Known simplifications

- Only real-time authorizations go down. Captures and refunds keep flowing, as real clearing files do.
- When catching up, the engine checks the company's balance **at catch-up time**, not at the moment of the swipe.
- The network's queue is a table in the same database as the engine. A real network keeps its own.
- The demo doesn't collect fronted money back from the company; the exposure balance just shows what's owed.
