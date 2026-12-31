# Logins

Every request says who is asking, and the engine checks two things: may this **role** do it, and does it belong to their **company**?

## Who can do what

| | Bank admin | Company finance admin | Card network | AI investigator |
|---|---|---|---|---|
| See companies, cards and payments | all | their own | no | no |
| Change cards and rules, top up | all | their own | no | no |
| Reconcile, and resolve differences | yes | no | no | no |
| Read the evidence behind a difference | in the dashboard | no | no | yes, and nothing else |
| Approve, charge, cancel, refund payments | no | no | yes | no |
| Demo buttons that affect everyone | yes, in the demo | no | no | no |

## How it works

1. **Sign in** with an email and password. Passwords are 12 to 72 characters and stored as bcrypt hashes. bcrypt only reads 72 bytes, so a longer one is refused rather than cut.
2. **Get a token**, a random value that works for 12 hours. The database only keeps its hash, so someone who reads the table still can't sign in.
3. **Role check** (`SecurityConfig`). Anything not listed there needs a sign-in, so a new endpoint starts closed. Open to everyone: signing in, the health check, and the API docs page, which shows no data.
4. **Company check** (`CompanyGuard`). Someone else's card gives the same "not found" as one that doesn't exist.

The live stream follows the same rule: a company only hears about its own payments.

The card network is a system, not a person, so it uses a key (`NETWORK_API_KEY`). It's checked in memory, so signing in adds no database call to a payment. The AI investigator has its own key (`INVESTIGATOR_KEY`), which can only read.

When someone resolves a reconciliation difference, their name comes from the login. The request can't choose it.

## Limits

**Wrong sign-ins**, counted over 15 minutes. After that, even the right password gets `429` until the oldest ones stop counting.

| Who is guessing | Wrong tries allowed |
|---|---|
| One address, one account | 5 |
| One address, any accounts | 20 |
| Any addresses, one account | 50 |

The last one is higher so a stranger can't easily lock you out. Signing in correctly clears your earlier typos. Behind a host like Railway, the visitor's address comes from the last entry the proxy adds to `X-Forwarded-For`, so a visitor can't make one up.

**Request size.** A clearing file can be 2 MB (`CLEARING_FILE_MAX_SIZE`) and anything else 64 KB. The server stops reading at the limit and answers `413`. Three files can be compared at once, so uploads can't use up the database connections payments need.

## The demo

With `DEMO_MODE=true`, visitors are signed in without a password as the bank's admin and can switch to a company to see its view. The simulator, phone payments and the outage switch only work in this mode. It's **off by default**. Never turn it on with real data.

## Checks before it starts

The app refuses to start, and says why, if:

| Setting | Why |
|---|---|
| `DEMO_MODE` on a database that has accounts with passwords | Anyone could get in as the bank's admin |
| `DEMO_MODE` together with `ADMIN_EMAIL` or `ADMIN_PASSWORD` | It's either a demo or it's real |
| `DEMO_SEED` or `SIMULATOR_AUTO_START` without `DEMO_MODE` | They'd add made-up companies or payments to real books |
| The default database password, unless the database is on the same computer | It's in this repo |
| `NETWORK_API_KEY` or `INVESTIGATOR_KEY` under 32 characters, or both the same | Too easy to guess, and the AI's key must only read |

The last two aren't checked in demo mode, where there's nothing real to protect. `StartupChecksTest` covers each one.

## Automatic scans

`.github/workflows/security.yml` runs on every pull request and every Monday:

| Scan | Looks for |
|---|---|
| OSV-Scanner | Libraries with known holes, in the engine, the dashboard and the investigator |
| Gitleaks | Passwords and keys, in every commit |
| CodeQL | Mistakes in our own code, such as SQL injection. Results are in the repo's Security tab |

## What's missing

Password resets and two-step sign-in. The network's key would be mutual TLS at a real bank.

`LimitsTest` covers the limits. `LoginsTest` calls every endpoint without a sign-in, and every company, card and payment endpoint as the wrong company.
