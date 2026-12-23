import { useCallback, useEffect, useRef, useState } from 'react'
import { api, type BankPayment, type CompanySummary, type Payee, type PaymentStatus } from '../lib/api'
import { clock, day, money, toCents } from '../lib/format'
import { uuid } from '../lib/uuid'
import { Empty, field, Label, PEOPLE, primaryButton, quietButton, Status, TabIntro, useAction } from './banking'

const STATUS: Record<PaymentStatus, { text: string; tone: 'good' | 'bad' | 'waiting' | 'plain' }> = {
  pending_approval: { text: 'Needs approval', tone: 'waiting' },
  processing: { text: 'On its way', tone: 'waiting' },
  settled: { text: 'Paid', tone: 'good' },
  rejected: { text: 'Rejected', tone: 'plain' },
  returned: { text: 'Sent back', tone: 'bad' },
}

const RETURN_REASONS: Record<string, string> = {
  R02: 'the account is closed',
  R03: 'no such account',
}

/** Real bank routing numbers (they have to pass the checksum), made-up accounts. */
const EXAMPLE_PAYEES = [
  { name: 'Harbor Street Offices', routing_number: '021000021', account_number: '4400118823' },
  { name: 'Northside Printing', routing_number: '011401533', account_number: '7100456712' },
  { name: 'Old Supplier (closed account)', routing_number: '091000019', account_number: '9900340000' },
]

export function PaymentsTab({ company, version, refresh }: { company: CompanySummary; version: number; refresh: () => void }) {
  const [payees, setPayees] = useState<Payee[] | null>(null)
  const [payments, setPayments] = useState<BankPayment[]>([])
  const [threshold, setThreshold] = useState<number | null>(null)
  const [me, setMe] = useState<string>(PEOPLE[0])

  const load = useCallback(() => {
    api.payees(company.id).then(setPayees).catch(() => {})
    api.bankPayments(company.id).then((r) => {
      setPayments(r.payments)
      setThreshold(r.approval_above_minor)
    }).catch(() => {})
  }, [company.id])
  useEffect(load, [load, version])

  const changed = () => {
    load()
    refresh()
  }
  const waiting = payments.filter((p) => p.status === 'pending_approval')
  const rest = payments.filter((p) => p.status !== 'pending_approval')

  return (
    <>
      <TabIntro title="Pay suppliers by bank transfer">
        Small payments go straight out. {threshold !== null && `Above ${money(threshold)} to one supplier in a day, `}
        a second person has to approve before any money moves, and nobody can approve their own payment.
      </TabIntro>
      <div className="grid grid-cols-[minmax(0,1fr)] gap-10 lg:grid-cols-[minmax(300px,380px)_minmax(0,1fr)]">
        <div>
          <p className="text-sm text-ink-soft">{company.name} can spend</p>
          <p className="mb-5 text-3xl font-bold tracking-tight tabular-nums">{money(company.available_minor)}</p>
          <Label text="You are (this demo has no logins)">
            <select value={me} onChange={(e) => setMe(e.target.value)} className={field}>
              {PEOPLE.map((p) => (
                <option key={p}>{p}</option>
              ))}
            </select>
          </Label>
          {payees && payees.length === 0 && <NoPayees companyId={company.id} onAdded={load} />}
          {payees && payees.length > 0 && <PayForm company={company} payees={payees} me={me} onPaid={changed} />}
          {payees && <AddPayee companyId={company.id} onAdded={load} />}
        </div>
        <div>
          {waiting.length > 0 && (
            <section aria-labelledby="waiting-title" className="mb-8">
              <h3 id="waiting-title" className="mb-3 text-lg font-semibold">
                Waiting for a second person
              </h3>
              <ul className="space-y-3">
                {waiting.map((p) => (
                  <WaitingPayment key={p.id} payment={p} me={me} onDone={changed} />
                ))}
              </ul>
            </section>
          )}
          <h3 className="mb-3 text-lg font-semibold">Payments</h3>
          {rest.length === 0 ? (
            <Empty>No payments sent yet.</Empty>
          ) : (
            <ul className="divide-y divide-rule rounded-lg bg-paper">
              {rest.map((p) => (
                <SentPayment key={p.id} payment={p} onDone={changed} />
              ))}
            </ul>
          )}
        </div>
      </div>
    </>
  )
}

function NoPayees({ companyId, onAdded }: { companyId: string; onAdded: () => void }) {
  const { busy, run, errorNote } = useAction()
  return (
    <div className="mt-6 rounded-lg bg-paper p-4 text-sm">
      <p>There’s nobody to pay yet. Add a supplier below, or start with three made-up ones. One has a closed account, so you can see a payment bounce.</p>
      <button
        type="button"
        disabled={busy}
        onClick={() =>
          run(async () => {
            for (const p of EXAMPLE_PAYEES) await api.addPayee(companyId, p)
            onAdded()
          })
        }
        className={`mt-3 ${primaryButton}`}
      >
        {busy ? 'Adding…' : 'Add example suppliers'}
      </button>
      {errorNote}
    </div>
  )
}

function PayForm({ company, payees, me, onPaid }: { company: CompanySummary; payees: Payee[]; me: string; onPaid: () => void }) {
  const [payeeId, setPayeeId] = useState(payees[0].id)
  const [amount, setAmount] = useState('450')
  const [memo, setMemo] = useState('')
  const [note, setNote] = useState<string | null>(null)
  const { busy, run, errorNote } = useAction()
  // One key per payment, kept until it succeeds: pressing Pay again after a network error can't pay twice
  const attempt = useRef<{ key: string; body: string } | null>(null)
  const cents = toCents(amount)

  function pay() {
    if (cents === undefined) return
    setNote(null)
    return run(async () => {
      const body = { payee_id: payeeId, amount_minor: cents, memo: memo.trim() || undefined, created_by: me }
      const fingerprint = JSON.stringify(body)
      if (attempt.current?.body !== fingerprint) attempt.current = { key: uuid(), body: fingerprint }
      const payment = await api.createBankPayment(company.id, body, attempt.current.key)
      attempt.current = null
      setMemo('')
      setNote(
        payment.status === 'pending_approval'
          ? 'No money has moved. Someone else has to approve this one: switch who you are, then approve it.'
          : `${money(payment.amount_minor)} is on its way to ${payment.payee_name}.`,
      )
      onPaid()
    })
  }

  return (
    <form
      className="mt-5 space-y-4"
      onSubmit={(e) => {
        e.preventDefault()
        void pay()
      }}
    >
      <Label text="Pay">
        <select value={payeeId} onChange={(e) => setPayeeId(e.target.value)} className={field}>
          {payees.map((p) => (
            <option key={p.id} value={p.id}>
              {p.name}, account {p.account_last4}
            </option>
          ))}
        </select>
      </Label>
      <Label text="Amount in dollars">
        <input inputMode="decimal" value={amount} onChange={(e) => setAmount(e.target.value)} className={field} aria-invalid={cents === undefined} />
      </Label>
      <Label text="What it’s for (optional)">
        <input value={memo} onChange={(e) => setMemo(e.target.value)} maxLength={140} placeholder="January rent" className={field} />
      </Label>
      <button type="submit" disabled={busy || cents === undefined} className={`w-full ${primaryButton}`}>
        {busy ? 'Sending…' : cents === undefined ? 'Enter an amount' : `Pay ${money(cents)}`}
      </button>
      {errorNote}
      {note && (
        <p role="status" className="rounded-md bg-paper px-3 py-2 text-sm">
          {note}
        </p>
      )}
    </form>
  )
}

function AddPayee({ companyId, onAdded }: { companyId: string; onAdded: () => void }) {
  const [open, setOpen] = useState(false)
  const [name, setName] = useState('')
  const [routing, setRouting] = useState('')
  const [account, setAccount] = useState('')
  const { busy, run, errorNote } = useAction()
  if (!open) {
    return (
      <button type="button" onClick={() => setOpen(true)} className="mt-5 text-sm font-semibold text-cobalt underline">
        Add a supplier
      </button>
    )
  }
  return (
    <form
      className="mt-6 space-y-3 border-t border-rule pt-5"
      onSubmit={(e) => {
        e.preventDefault()
        void run(async () => {
          await api.addPayee(companyId, { name, routing_number: routing.trim(), account_number: account.trim() })
          setOpen(false)
          setName('')
          setRouting('')
          setAccount('')
          onAdded()
        })
      }}
    >
      <h3 className="font-semibold">Add a supplier</h3>
      <p className="text-sm text-ink-soft">Use made-up details, for example routing number 021000021. Accounts ending in 0000 bounce.</p>
      <Label text="Name">
        <input required maxLength={100} value={name} onChange={(e) => setName(e.target.value)} className={field} />
      </Label>
      <Label text="Routing number (9 digits)">
        <input required inputMode="numeric" value={routing} onChange={(e) => setRouting(e.target.value)} className={field} />
      </Label>
      <Label text="Account number (only the last 4 digits are kept)">
        <input required inputMode="numeric" value={account} onChange={(e) => setAccount(e.target.value)} className={field} />
      </Label>
      <div className="flex gap-2">
        <button type="submit" disabled={busy} className={primaryButton}>
          Add supplier
        </button>
        <button type="button" onClick={() => setOpen(false)} className={quietButton}>
          Cancel
        </button>
      </div>
      {errorNote}
    </form>
  )
}

function WaitingPayment({ payment: p, me, onDone }: { payment: BankPayment; me: string; onDone: () => void }) {
  const { busy, run, errorNote } = useAction()
  const decide = (decision: 'approve' | 'reject') =>
    run(async () => {
      await api.decideBankPayment(p.id, decision, me)
      onDone()
    })
  return (
    <li className="rounded-lg border-2 border-held bg-paper p-4">
      <div className="flex flex-wrap items-baseline justify-between gap-x-4">
        <p className="font-semibold">{p.payee_name}</p>
        <p className="text-lg font-bold tabular-nums">{money(p.amount_minor)}</p>
      </div>
      <p className="text-sm text-ink-soft">
        Created by {p.created_by}, {day(p.created_at)} at {clock(p.created_at)}
        {p.memo && ` · ${p.memo}`}
      </p>
      <div className="mt-3 flex gap-2">
        <button type="button" disabled={busy} onClick={() => decide('approve')} className="rounded-md bg-approve px-3 py-1.5 text-sm font-semibold text-white disabled:opacity-60">
          Approve as {me}
        </button>
        <button type="button" disabled={busy} onClick={() => decide('reject')} className={quietButton}>
          Reject
        </button>
      </div>
      {errorNote}
    </li>
  )
}

function SentPayment({ payment: p, onDone }: { payment: BankPayment; onDone: () => void }) {
  const { busy, run, errorNote } = useAction()
  const status = STATUS[p.status]
  return (
    <li className="px-4 py-3">
      <div className="flex items-baseline gap-4">
        <p className="min-w-0 flex-1 truncate font-medium">{p.payee_name}</p>
        <Status tone={status.tone}>{status.text}</Status>
        <p className={`w-28 text-right font-semibold tabular-nums ${p.status === 'rejected' || p.status === 'returned' ? 'text-ink-soft line-through' : ''}`}>
          {money(p.amount_minor)}
        </p>
      </div>
      <div className="flex flex-wrap items-baseline justify-between gap-x-4 text-sm text-ink-soft">
        <p>
          {day(p.created_at)} · by {p.created_by}
          {p.decided_by && `, ${p.status === 'rejected' ? 'rejected' : 'approved'} by ${p.decided_by}`}
          {p.memo && ` · ${p.memo}`}
          {p.return_code && ` · ${RETURN_REASONS[p.return_code] ?? 'sent back'} (${p.return_code}), money returned`}
        </p>
        {p.status === 'settled' && (
          <button
            type="button"
            disabled={busy}
            onClick={() =>
              run(async () => {
                await api.returnBankPayment(p.id)
                onDone()
              })
            }
            className="underline hover:text-ink"
          >
            Simulate the bank sending it back
          </button>
        )}
      </div>
      {errorNote}
    </li>
  )
}
