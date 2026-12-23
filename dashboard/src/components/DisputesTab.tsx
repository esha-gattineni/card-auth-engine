import { useCallback, useEffect, useState } from 'react'
import { api, type CompanySummary, type DisputableCharge, type Dispute, type DisputeReason, type DisputeStatus } from '../lib/api'
import { clock, day, mccLabel, money, toCents } from '../lib/format'
import { Empty, field, Label, primaryButton, quietButton, Status, TabIntro, useAction } from './banking'

const REASONS: Record<DisputeReason, string> = {
  not_received: 'Never arrived',
  not_as_described: 'Not what was ordered',
  duplicate: 'Charged twice',
  wrong_amount: 'Wrong amount',
  fraud: 'We didn’t make this purchase',
}

const STATUS: Record<DisputeStatus, { text: string; tone: 'good' | 'bad' | 'waiting' }> = {
  waiting_for_merchant: { text: 'Waiting for the merchant', tone: 'waiting' },
  under_review: { text: 'The network is deciding', tone: 'waiting' },
  won: { text: 'Won, money kept', tone: 'good' },
  lost: { text: 'Lost, charge stands', tone: 'bad' },
}

export function DisputesTab({ company, version, refresh }: { company: CompanySummary; version: number; refresh: () => void }) {
  const [disputes, setDisputes] = useState<Dispute[]>([])
  const [charges, setCharges] = useState<DisputableCharge[]>([])
  const [selected, setSelected] = useState<DisputableCharge | null>(null)

  const load = useCallback(() => {
    api.disputes(company.id).then(setDisputes).catch(() => {})
    api.disputableCharges(company.id).then(setCharges).catch(() => {})
  }, [company.id])
  useEffect(load, [load, version])

  const changed = () => {
    load()
    refresh()
  }

  return (
    <>
      <TabIntro title="Dispute a charge">
        Something wrong with a charge? The company gets the money back right away as a temporary credit. The merchant then
        has 30 days to answer. If the company wins, the merchant pays. If it loses, the credit is taken back.
      </TabIntro>
      <div className="grid grid-cols-[minmax(0,1fr)] gap-10 lg:grid-cols-2">
        <section aria-labelledby="charges-title">
          <h3 id="charges-title" className="mb-3 text-lg font-semibold">
            Recent charges
          </h3>
          {charges.length === 0 ? (
            <Empty>No charges to dispute yet. Swipe a card on the Live tab, and its final charge shows up here a few seconds later.</Empty>
          ) : (
            <ul className="divide-y divide-rule rounded-lg bg-paper">
              {charges.map((c) => (
                <li key={c.authorization_id} className="px-4 py-3">
                  <div className="flex items-center gap-3 sm:gap-4">
                    <div className="min-w-0 flex-1">
                      <p className="truncate font-medium">{c.merchant_name}</p>
                      <p className="truncate text-sm text-ink-soft">
                        {day(c.created_at)} at {clock(c.created_at)} · {mccLabel(c.mcc)} · card {c.card_last4}
                      </p>
                    </div>
                    <p className="font-semibold tabular-nums">{money(c.disputable_minor)}</p>
                    <button
                      type="button"
                      aria-expanded={selected?.authorization_id === c.authorization_id}
                      aria-label={`Dispute ${money(c.disputable_minor)} at ${c.merchant_name}`}
                      onClick={() => setSelected(selected?.authorization_id === c.authorization_id ? null : c)}
                      className={quietButton}
                    >
                      Dispute
                    </button>
                  </div>
                  {selected?.authorization_id === c.authorization_id && (
                    <DisputeForm
                      charge={c}
                      onOpened={() => {
                        setSelected(null)
                        changed()
                      }}
                    />
                  )}
                </li>
              ))}
            </ul>
          )}
        </section>
        <section aria-labelledby="disputes-title">
          <h3 id="disputes-title" className="mb-3 text-lg font-semibold">
            Disputes
          </h3>
          {disputes.length === 0 ? (
            <Empty>No disputes. Pick a charge to open one.</Empty>
          ) : (
            <ul className="space-y-3">
              {disputes.map((d) => (
                <DisputeItem key={d.id} dispute={d} onDone={changed} />
              ))}
            </ul>
          )}
        </section>
      </div>
    </>
  )
}

function DisputeForm({ charge, onOpened }: { charge: DisputableCharge; onOpened: () => void }) {
  const [reason, setReason] = useState<DisputeReason>('not_received')
  const [amount, setAmount] = useState((charge.disputable_minor / 100).toFixed(2))
  const [note, setNote] = useState('')
  const { busy, run, errorNote } = useAction()
  const cents = toCents(amount)
  return (
    <form
      className="mt-3 space-y-3 border-t border-rule pt-3"
      onSubmit={(e) => {
        e.preventDefault()
        void run(async () => {
          await api.openDispute(charge.authorization_id, { reason, amount_minor: cents, note: note.trim() || undefined })
          onOpened()
        })
      }}
    >
      <div className="grid gap-3 sm:grid-cols-2">
        <Label text="What went wrong?">
          <select value={reason} onChange={(e) => setReason(e.target.value as DisputeReason)} className={field}>
            {Object.entries(REASONS).map(([id, text]) => (
              <option key={id} value={id}>
                {text}
              </option>
            ))}
          </select>
        </Label>
        <Label text="Amount in dollars">
          <input inputMode="decimal" value={amount} onChange={(e) => setAmount(e.target.value)} className={field} aria-invalid={cents === undefined} />
        </Label>
      </div>
      <Label text="Note (optional)">
        <input maxLength={1000} value={note} onChange={(e) => setNote(e.target.value)} className={field} />
      </Label>
      {reason === 'fraud' && <p className="text-sm text-held">This also freezes card {charge.card_last4}, because someone else may have its number.</p>}
      <button type="submit" disabled={busy || cents === undefined} className={primaryButton}>
        {busy ? 'Opening…' : 'Open dispute'}
      </button>
      {errorNote}
    </form>
  )
}

function DisputeItem({ dispute: d, onDone }: { dispute: Dispute; onDone: () => void }) {
  const { busy, run, errorNote } = useAction()
  const act = (action: () => Promise<unknown>) =>
    run(async () => {
      await action()
      onDone()
    })
  const status = STATUS[d.status]
  return (
    <li className="rounded-lg bg-paper p-4">
      <div className="flex flex-wrap items-baseline justify-between gap-x-4">
        <p className="font-semibold">
          {d.merchant_name}, <span className="tabular-nums">{money(d.amount_minor)}</span>
        </p>
        <Status tone={status.tone}>{status.text}</Status>
      </div>
      <p className="text-sm text-ink-soft">
        {REASONS[d.reason]} · card {d.card_last4} · opened {day(d.created_at)}
        {d.status === 'waiting_for_merchant' && ` · merchant must answer by ${day(d.respond_by)}`}
      </p>
      {d.note && <p className="mt-1 text-sm">“{d.note}”</p>}
      {d.merchant_evidence && <p className="mt-1 text-sm">Merchant: “{d.merchant_evidence}”</p>}
      {d.resolution && <p className="mt-1 text-sm">{d.resolution}.</p>}
      {d.unrecovered_minor > 0 && (
        <p className="mt-1 text-sm text-decline">
          {money(d.unrecovered_minor)} of the credit was already spent, so the bank takes that loss.
        </p>
      )}
      {(d.status === 'waiting_for_merchant' || d.status === 'under_review') && (
        <div className="mt-3 flex flex-wrap items-center gap-2 text-sm">
          <span className="text-ink-soft">Play the network:</span>
          {d.status === 'waiting_for_merchant' && (
            <button type="button" disabled={busy} className={quietButton} onClick={() => act(() => api.merchantAnswers(d.id, 'Delivered, and signed for at the front desk.'))}>
              Merchant answers
            </button>
          )}
          <button type="button" disabled={busy} className={quietButton} onClick={() => act(() => api.decideDispute(d.id, 'won'))}>
            Company wins
          </button>
          <button type="button" disabled={busy} className={quietButton} onClick={() => act(() => api.decideDispute(d.id, 'lost'))}>
            Merchant wins
          </button>
        </div>
      )}
      {errorNote}
    </li>
  )
}
