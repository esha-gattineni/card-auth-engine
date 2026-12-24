# Card Authorization Engine

When someone taps a company card, this service says **yes or no**, keeps the money right even when things fail, and finds any mismatch with the card network's records.

### ▶ [Try the live demo](https://card-auth-engine.vercel.app)

No sign-up or password needed. Built with Java 21, Spring Boot, PostgreSQL and React.

[![The app running: a swipe is declined, then approved, a repeated payment is held once, a fraud attack is caught, reconciliation finds five differences, and a company sees only its own cards](docs/demo.gif)](https://card-auth-engine.vercel.app)

## What it does

1. **Approves payments safely.** Two cards can go for the last $100 at once, or a shop can send the same payment twice. The money is only used once.
2. **Survives crashes.** Approvals made during an outage are saved before the shop hears "yes".
3. **Reconciles.** It compares the card network's clearing records with its own and explains every difference.
4. **Investigates with AI** *(planned)*. An agent gathers the evidence behind a mismatch and suggests what to do.

**One rule everywhere:** the engine controls the money. Finding a problem never changes the books. A person decides, and any correction is a new ledger entry.

## How one payment works

**Tap → Check → Hold → Charge → Reconcile**

Someone pays $50 at a cafe. The engine checks the card, its limits and the company's balance, then sets $50 aside. Later the cafe takes the money. Finally, the charge is compared with the network's records.

## What happens when things go wrong

| Problem | Result |
|---|---|
| Same payment sent twice | Same answer, money held once |
| Old payment ID used for a different payment | Refused, with an alert |
| Two cards spend the last of the money at once | Only one gets through |
| Server crashes during an outage | Approved payments are still recorded |

Crash test: 20 payments were approved during an outage, then the server was force-killed. Before the fix, 0 were recorded after restart. After it, all 20 were.

## What reconciliation finds

| Case | Meaning |
|---|---|
| Missing clearing | Approved, but the network never sent a charge for it |
| Unmatched presentment | Charged, but never approved |
| Duplicate presentment | The network sent the same charge twice |
| Amount mismatch | Approved $100, charged $120 |
| Reversal/clearing conflict | Cancelled, but still charged |

More: [how reconciliation works](docs/reconciliation.md).

## AI investigator (planned)

A LangGraph agent will read a mismatch's history through read-only tools, cite the records it used, and recommend a next step. It will have no way to move money or close a case. It will be scored on 30 to 50 cases with known answers, including ones that try to trick it.

## Run it

You need Java 21, Docker and Node 20+.

```
make run         # the engine
make dashboard   # the dashboard, at localhost:5173
make test        # all the tests
```

## Limits

The card network is simulated, and the demo lets anyone in without a password. This is a portfolio project, not a real bank system. More detail is in [docs](docs/).
