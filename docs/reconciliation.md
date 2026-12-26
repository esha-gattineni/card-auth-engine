# Reconciliation

Our books say what we approved and charged. The card network keeps its own list. This compares the two.

## The words

| Word | Meaning |
|---|---|
| Authorization | We said yes, and the money is held |
| Clearing | The network tells us the final amount |
| Presentment | One record in the network's clearing file |
| Settlement | The banks actually pay each other. It comes after clearing and **isn't part of this project** |

A record in the clearing file is therefore not proof that money has reached a bank.

## The five cases

| What happened | Reported as | If you correct the books |
|---|---|---|
| We approved it, no clearing record came | Missing clearing | The held money goes back to the company. If we had already charged it, the charge is given back |
| A clearing record for something we never approved, or declined | Unmatched presentment | Nothing to correct, we never charged anyone |
| The same clearing record twice, even in files days apart | Duplicate presentment | Nothing to correct, we charged it once |
| Approved $100, cleared $120, or our books charged another amount | Amount mismatch | The company is charged what the network charged |
| Cancelled, then cleared anyway | Reversal/clearing conflict | The company is charged after all |

An approval counts as missing after 3 days (`CLEARING_DUE_DAYS`). Before that, it's just waiting.

**Tips.** A restaurant can charge up to 20% more than we approved. If our books already accepted that charge, both sides agree and nothing is reported. If they didn't, it's an amount mismatch. A correction can't go above the 20% either.

The AI can look into any of these and suggest what to do. See [investigator.md](investigator.md).

## Finding is separate from fixing

1. **Find.** Comparing a file only writes down the differences and why. It never moves money.
2. **Decide.** A person writes a note. That can be all, for example "asked the network to fix it".
3. **Correct, only if asked.** This adds a **new** ledger entry for the difference. The original entries stay. The amount is worked out from the books as they are at that moment, so if a late charge has arrived in the meantime the correction is refused instead of charging twice.

Each decision keeps who, when, why, and which ledger entries it added. The database refuses to change or delete it. "Who" is the signed-in person, never a name sent with the request. Only the bank's staff can do this, because the network's file covers every company.

## The file

```
HEADER,2026-01-31,2026-01-31T18:00:00Z
clr_123,auth_987,4900
TRAILER,1,4900
```

Each record is a clearing id, the authorization it belongs to, and the amount in cents. The trailer has the number of records and their total. If they don't match, the file was cut short and is refused.

## Try it

The Reconciliation tab has a button, "Try five new examples". Each press makes one mismatch of every kind, plus a few payments that agree. The shops, the amounts and what went wrong are picked at random, so no two presses are the same ([`RandomExamples`](../src/main/java/com/cardauth/engine/reconciliation/RandomExamples.java)). The payments go through the real code. Their ids don't say what went wrong, so the AI has to find out from the records.

Most tests use fixed payments instead, so they always know the right answer (`ExampleCases` and [five-cases.csv](../src/test/resources/reconciliation/five-cases.csv)).

Refunds aren't compared yet, only charges.
