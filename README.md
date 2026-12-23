# Card Authorization Engine

When someone taps a company card, this service says **yes or no**, and keeps the money right even when things fail.

**[Live demo](https://card-auth-engine.vercel.app)** · Java 21, Spring Boot, PostgreSQL, React

## The two problems it solves

1. **Never spend the same money twice.** Two cards can go for the last $100 at the same moment, or a shop can send the same payment again. The money is only used once.
2. **Never lose an approved payment in a crash.** Every approval made during an outage is saved before the shop hears "yes".

I tested the second one by approving 20 payments during an outage, then force-killing the server:

| | Approved | Recorded after restart |
|---|---|---|
| Before the fix | 20 | 0 |
| After the fix | 20 | 20 |

## How one payment works

1. **Tap.** Someone pays $50 at a cafe.
2. **Check.** Is the card active? Is it within its limits? Does the company have $50?
3. **Hold.** If yes, $50 is set aside so nothing else can spend it.
4. **Charge.** Later, the cafe takes the money. If it cancels, the $50 goes back.

Every movement is recorded twice, out of one account and into another. The database rejects anything that doesn't balance.

## When things go wrong

| Problem | Result |
|---|---|
| The same payment is sent twice | Same answer, money held once |
| An old payment ID is used for a different payment | Refused, with an alert |
| Two cards spend the last of the money at once | Only one gets through |
| The server crashes during an outage | Approved payments are still recorded |

## Run it

You need Java 21, Docker and Node 20+.

```
make run         # the engine
make dashboard   # the dashboard, at localhost:5173
make test        # all the tests
```

## What it isn't

The card network is simulated, and there are no logins yet. This is a learning project, not a real bank system.

More detail is in [docs](docs/).
