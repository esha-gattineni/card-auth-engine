import { useState } from 'react'
import { api, type Card, type CompanySummary, type DoubleSwipeResult, type SimulatedSwipe } from '../lib/api'
import { DECLINE_LABELS, mccLabel, money, velocityText } from '../lib/format'
import { RulesEditor } from './RulesEditor'
import { ShadowStatus } from './RuleLab'
import { AgentPanel } from './AgentPanel'

interface Props {
  companies: CompanySummary[]
  companyId: string | null
  onCompany: (id: string) => void
  cards: Card[]
  cardId: string | null
  onCard: (id: string) => void
  refresh: () => void
  /** Bumped when an agent approval changes, so the agent panel re-reads. */
  approvalVersion?: number
}

/** Left column: pick a company and card, see the money, and swipe. */
export function CardPanel({ companies, companyId, onCompany, cards, cardId, onCard, refresh, approvalVersion }: Props) {
  const company = companies.find((c) => c.id === companyId)
  const card = cards.find((c) => c.id === cardId)

  return (
    <section aria-label="Company and card" className="space-y-6">
      <CompanyPicker companies={companies} companyId={companyId} onCompany={onCompany} />
      {company && <Balance company={company} refresh={refresh} />}
      {cards.length > 0 && <CardPicker cards={cards} cardId={cardId} onCard={onCard} />}
      {card && <CardFace card={card} />}
      {card && <CardRules card={card} refresh={refresh} />}
      {card && <SwipeActions card={card} refresh={refresh} />}
      {companyId && <AgentPanel companyId={companyId} refresh={refresh} approvalVersion={approvalVersion} />}
    </section>
  )
}

export function CompanyPicker({ companies, companyId, onCompany }: Pick<Props, 'companies' | 'companyId' | 'onCompany'>) {
  return (
    <div role="radiogroup" aria-label="Company" className="flex flex-wrap gap-2">
      {companies.map((c) => {
        const selected = c.id === companyId
        return (
          <button
            key={c.id}
            role="radio"
            aria-checked={selected}
            onClick={() => onCompany(c.id)}
            className={`rounded-full px-4 py-1.5 text-sm font-medium transition-colors ${
              selected ? 'bg-ink text-paper' : 'bg-desk-deep text-ink hover:bg-rule'
            }`}
          >
            {c.name}
          </button>
        )
      })}
    </div>
  )
}

function Balance({ company, refresh }: { company: CompanySummary; refresh: () => void }) {
  const [busy, setBusy] = useState(false)
  const total = company.available_minor + company.held_minor
  const heldShare = total === 0 ? 0 : (company.held_minor / total) * 100

  async function topUp() {
    setBusy(true)
    try {
      await api.topUp(company.id, 1_000_000)
      refresh()
    } finally {
      setBusy(false)
    }
  }

  return (
    <div>
      <div className="flex items-end justify-between gap-4">
        <div>
          <p className="text-sm text-ink-soft">{company.name} can spend</p>
          <p className="text-3xl font-bold tabular-nums tracking-tight">{money(company.available_minor)}</p>
        </div>
        <button
          onClick={topUp}
          disabled={busy}
          className="rounded-md border border-ink/25 px-3 py-1.5 text-sm font-medium hover:bg-paper disabled:opacity-50"
        >
          {busy ? 'Adding…' : 'Add $10,000'}
        </button>
      </div>
      <div
        className="mt-3 flex h-3 overflow-hidden rounded-full bg-cobalt"
        role="img"
        aria-label={`${money(company.available_minor)} available, ${money(company.held_minor)} held`}
      >
        <div className="hatched h-full transition-[width] duration-500" style={{ width: `${heldShare}%` }} />
      </div>
      <div className="mt-1.5 flex justify-between text-sm">
        <span className="text-held">{money(company.held_minor)} held for approved swipes</span>
        <span className="text-ink-soft tabular-nums">{money(total)} in total</span>
      </div>
    </div>
  )
}

function CardPicker({ cards, cardId, onCard }: Pick<Props, 'cards' | 'cardId' | 'onCard'>) {
  return (
    <div>
      <h2 className="mb-2 text-sm font-semibold">Cards</h2>
      <ul className="divide-y divide-rule border-y border-rule">
        {cards.map((c) => (
          <li key={c.id}>
            <button
              onClick={() => onCard(c.id)}
              aria-pressed={c.id === cardId}
              className={`flex w-full items-center justify-between gap-3 px-2 py-2 text-left text-sm ${
                c.id === cardId ? 'bg-paper font-semibold' : 'hover:bg-desk-deep/60'
              }`}
            >
              <span className="truncate">{c.cardholder_name}</span>
              <span className="flex shrink-0 items-center gap-2 tabular-nums">
                {c.status !== 'active' && (
                  <span className={c.status === 'frozen' ? 'text-cobalt' : 'text-ink-soft'}>{c.status}</span>
                )}
                <span className="text-ink-soft">{c.last4}</span>
              </span>
            </button>
          </li>
        ))}
      </ul>
    </div>
  )
}

function CardFace({ card }: { card: Card }) {
  const frozen = card.status === 'frozen'
  const closed = card.status === 'closed'
  return (
    <div
      className={`card-plastic relative aspect-[1.586] w-full max-w-sm overflow-hidden rounded-2xl p-5 text-white shadow-[0_18px_30px_-18px_rgb(23_45_120/0.8)] ${
        closed ? 'grayscale' : ''
      }`}
    >
      <div className="h-8 w-11 rounded-md bg-gradient-to-br from-[#e9d9a6] to-[#b89b4e]" aria-hidden />
      <p className="mt-6 font-receipt text-xl tracking-[0.18em] tabular-nums" aria-label={`Card ending ${card.last4}`}>
        •••• •••• •••• {card.last4}
      </p>
      <p className="mt-3 truncate text-sm font-medium opacity-90">{card.cardholder_name}</p>
      {(frozen || closed) && (
        <div className="absolute inset-0 grid place-items-center bg-white/35 backdrop-blur-[2px]">
          <span className="rounded-full bg-white/90 px-4 py-1 text-sm font-semibold text-cobalt-deep">
            {frozen ? 'Frozen: every swipe is declined' : 'Closed for good'}
          </span>
        </div>
      )}
    </div>
  )
}

function CardRules({ card, refresh }: { card: Card; refresh: () => void }) {
  const [editing, setEditing] = useState(false)
  const c = card.controls
  const monthly = c.monthly_limit_minor
  const used = monthly ? Math.min(100, (card.spent_this_month_minor / monthly) * 100) : 0
  const rules: string[] = []
  if (c.per_txn_limit_minor) rules.push(`Up to ${money(c.per_txn_limit_minor)} per purchase`)
  if (c.allowed_mccs) rules.push(`Only ${c.allowed_mccs.map(mccLabel).join(', ').toLowerCase()}`)
  if (c.blocked_mccs) rules.push(`Never ${c.blocked_mccs.map(mccLabel).join(' or ').toLowerCase()}`)
  for (const v of c.velocity ?? []) rules.push(`At most ${velocityText(v)}`)

  return (
    <div className="space-y-3 text-sm">
      {monthly ? (
        <div>
          <div className="flex justify-between">
            <span>Spent this month</span>
            <span className="tabular-nums">
              {money(card.spent_this_month_minor)} of {money(monthly)}
            </span>
          </div>
          <div className="mt-1.5 h-1.5 overflow-hidden rounded-full bg-desk-deep">
            <div className="h-full bg-ink transition-[width] duration-500" style={{ width: `${used}%` }} />
          </div>
        </div>
      ) : (
        <p>No monthly limit. Spent {money(card.spent_this_month_minor)} this month.</p>
      )}
      <ShadowStatus card={card} refresh={refresh} />
      {editing ? (
        <RulesEditor
          key={card.id}
          card={card}
          onSaved={() => {
            setEditing(false)
            refresh()
          }}
          onCancel={() => setEditing(false)}
        />
      ) : (
        <div className="flex items-start justify-between gap-3">
          {rules.length > 0 ? (
            <ul className="list-disc space-y-0.5 pl-5 text-ink-soft">
              {rules.map((r) => (
                <li key={r}>{r}</li>
              ))}
            </ul>
          ) : (
            <p className="text-ink-soft">No spending rules on this card.</p>
          )}
          {card.status !== 'closed' && (
            <button onClick={() => setEditing(true)} className="shrink-0 text-cobalt underline">
              Edit rules
            </button>
          )}
        </div>
      )}
    </div>
  )
}

function SwipeActions({ card, refresh }: { card: Card; refresh: () => void }) {
  const [busy, setBusy] = useState<string | null>(null)
  const [note, setNote] = useState<string | null>(null)

  async function run(label: string, action: () => Promise<string | void>) {
    setBusy(label)
    setNote(null)
    try {
      const message = await action()
      if (message) setNote(message)
    } catch (e) {
      setNote(e instanceof Error ? e.message : 'Something went wrong')
    } finally {
      setBusy(null)
      refresh()
    }
  }

  const describeDouble = (r: DoubleSwipeResult) =>
    r.same_answer && r.authorizations_created === 1
      ? `Sent the same swipe twice at once. Both got the same answer (${
          r.first.approved ? 'approved' : DECLINE_LABELS[r.first.decline_reason!].toLowerCase()
        }) and only one was recorded.`
      : 'Duplicate check failed: two different answers came back.'

  const describeSwipe = (r: SimulatedSwipe) =>
    r.stand_in
      ? r.stand_in.approved
        ? 'The engine is offline, so the card network approved this with its backup rules. It will sync when the engine is back.'
        : `The engine is offline and the card network declined it: ${r.stand_in.reason ?? 'backup rules'}.`
      : undefined

  const closed = card.status === 'closed'
  return (
    <div className="space-y-2">
      <div className="grid grid-cols-2 gap-2">
        <button
          onClick={() => run('swipe', async () => describeSwipe(await api.swipe(card.id)))}
          disabled={busy !== null}
          className="rounded-md bg-cobalt px-3 py-2.5 text-sm font-semibold text-white hover:bg-cobalt-deep disabled:opacity-60"
        >
          {busy === 'swipe' ? 'Swiping…' : 'Swipe this card'}
        </button>
        <button
          onClick={() => run('double', async () => describeDouble(await api.doubleSwipe(card.id)))}
          disabled={busy !== null}
          className="rounded-md border border-cobalt px-3 py-2.5 text-sm font-semibold text-cobalt hover:bg-paper disabled:opacity-60"
        >
          {busy === 'double' ? 'Sending…' : 'Send it twice at once'}
        </button>
      </div>
      {!closed && (
        <button
          onClick={() =>
            run('freeze', async () => void (await api.setCardStatus(card.id, card.status === 'frozen' ? 'active' : 'frozen')))
          }
          disabled={busy !== null}
          className="w-full rounded-md px-3 py-2 text-sm font-medium text-ink-soft hover:bg-desk-deep disabled:opacity-60"
        >
          {card.status === 'frozen' ? 'Unfreeze card' : 'Freeze card'}
        </button>
      )}
      {note && (
        <p role="status" className="rounded-md bg-paper px-3 py-2 text-sm">
          {note}
        </p>
      )}
    </div>
  )
}
