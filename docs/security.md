# Logins

Every request says who is asking, and the engine checks two things: may this **role** do it, and does it belong to their **company**?

## Who can do what

| | Bank admin | Company finance admin | Card network |
|---|---|---|---|
| See companies, cards and payments | all | their own | no |
| Change cards and rules, top up | all | their own | no |
| Reconcile, and resolve differences | yes | no | no |
| Approve, charge, cancel, refund payments | no | no | yes |
| Demo buttons that affect everyone | yes, in the demo | no | no |

## How it works

1. **Sign in** with an email and password. Passwords are stored as bcrypt hashes.
2. **Get a token**, a random value that works for 12 hours. The database only keeps its hash, so someone who reads the table still can't sign in.
3. **Role check** (`SecurityConfig`). Anything not listed there needs a sign-in, so a new endpoint starts closed.
4. **Company check** (`CompanyGuard`). Someone else's card gives the same "not found" as one that doesn't exist.

The live stream follows the same rule: a company only hears about its own payments.

The card network is a system, not a person, so it uses a key (`NETWORK_API_KEY`). It's checked in memory, so signing in adds no database call to a payment.

When someone resolves a reconciliation difference, their name comes from the login. The request can't choose it.

## The demo

With `DEMO_MODE=true`, visitors are signed in without a password as the bank's admin and can switch to a company to see its view. The simulator, phone payments and the outage switch only work in this mode. It's **off by default**. Never turn it on with real data.

## What's missing

Limits on repeated sign-in attempts, password resets and two-step sign-in. The network's key would be mutual TLS at a real bank.

`LoginsTest` calls every endpoint without a sign-in, and every company, card and payment endpoint as the wrong company.
