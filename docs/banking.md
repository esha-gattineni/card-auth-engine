# Banking: payments, disputes, settlement, statements

The card engine decides swipes. These four tabs cover the rest of a company's money. Everything moves through the same double-entry ledger.

## Payments

A company pays a supplier by bank transfer.

1. **Create.** If this payment plus everything sent to that supplier in the last 24 hours is $1,000 or less, it goes straight out. Otherwise it waits, and no money moves.
2. **Approve.** Someone other than the creator approves it. The database enforces this too.
3. **In transit.** The money leaves the company's balance and waits for the bank.
4. **Settled, or returned.** The bank confirms it, or sends it back and the company gets the money again.

| Step | Out of | Into |
|---|---|---|
| Sent | company available | payments in transit |
| Settled | payments in transit | external bank |
| Returned | wherever it had got to | company available |

The bank is simulated. Payments settle after 20 seconds, and accounts ending in `0000` bounce with `R03`, the US bank network's code for "no such account".

## Disputes

A cardholder says a charge is wrong.

1. **Open.** The company gets the money back straight away as a temporary credit, fronted by the bank. A fraud dispute also freezes the card.
2. **The merchant answers** within 30 days. If it doesn't, the company wins.
3. **The network decides.**

| Result | Out of | Into |
|---|---|---|
| Opened | dispute credits (the bank) | company available |
| Won | network settlement (the merchant) | dispute credits |
| Lost | company available | dispute credits |

If the company loses but already spent the credit, the engine takes back what is there. The rest stays on the dispute credits account as the bank's loss.

A charge can be disputed for 120 days, and never for more than what's left after refunds and earlier disputes. Refunds and disputes lock the same row, so the same money can't come back twice.

## Settlement

Our ledger says what *should* have gone through the card network. The network's daily file says what *did*.

```
HEADER,2026-01-31,2026-01-31T18:00:00Z
charge,cap_123,4900
refund,ref_456,1000
TRAILER,2,3900
```

The trailer holds the line count and total. If they don't match the lines, the file was cut short or changed, and it's refused.

Then every line is matched by type and id. What's left over is one of four kinds:

| Kind | Meaning |
|---|---|
| Missing from the file | We recorded it, the network didn't |
| Missing from our books | The network has it, we don't |
| Different amounts | Both have it, the amounts disagree |
| Listed twice | The network would take the money a second time |

A person resolves each one with a note. The books are never changed automatically.

## Statements

A month of a company's money, computed from the ledger. Balances count available and held money together, so holds don't show up as spending. Months are in UTC. The page checks that the opening balance plus every line equals the closing balance, and that this month's closing balance is exactly what the accounts hold.

## Settings

| Variable | Default |
|---|---|
| `PAYMENT_APPROVAL_ABOVE_MINOR` | `100000` ($1,000) |
| `PAYMENT_SETTLE_SECONDS` | `20` |
| `DISPUTE_RESPONSE_DAYS` | `30` |
