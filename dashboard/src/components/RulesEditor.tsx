import { useState } from 'react'
import { api, type BacktestReport, type Card, type CardControls, type RuleDraft, type VelocityLimit } from '../lib/api'
import { copilotCost, MCC_LABELS, mccLabel } from '../lib/format'
import { useCopilot } from '../lib/useCopilot'
import { BacktestView } from './RuleLab'

type ChipState = 'any' | 'only' | 'never'

const NEXT: Record<ChipState, ChipState> = { any: 'only', only: 'never', never: 'any' }

const toDollars = (cents?: number | null) => (cents === undefined || cents === null ? '' : String(cents / 100))

/** Every category the editor shows: the common ones, plus any this card or a draft uses. */
const chipKeys = (...controls: CardControls[]) =>
  [...new Set([...Object.keys(MCC_LABELS), ...controls.flatMap((c) => [...(c.allowed_mccs ?? []), ...(c.blocked_mccs ?? [])])])]

const chipsFor = (c: CardControls, keys: string[]): Record<string, ChipState> =>
  Object.fromEntries(
    keys.map((mcc) => [mcc, c.allowed_mccs?.includes(mcc) ? 'only' : c.blocked_mccs?.includes(mcc) ? 'never' : 'any']),
  )

function toCents(value: string): number | null | 'invalid' {
  const trimmed = value.trim()
  if (trimmed === '') return null
  if (!/^\d+(\.\d{1,2})?$/.test(trimmed)) return 'invalid'
  const cents = Math.round(Number(trimmed) * 100)
  return cents > 0 ? cents : 'invalid'
}

/**
 * Edit a card's spending rules in place. Tap a category to cycle it between
 * "any", "only these" (allowed list) and "never" (blocked list).
 */
/** The editor's two velocity fields: swipes per hour, and dollars per day. Other windows are kept as they are. */
const perHour = (c: CardControls) => c.velocity?.find((v) => v.window_minutes === 60 && v.max_count !== undefined)?.max_count
const perDay = (c: CardControls) =>
  c.velocity?.find((v) => v.window_minutes === 1440 && v.max_amount_minor !== undefined)?.max_amount_minor

export function RulesEditor({ card, onSaved, onCancel }: { card: Card; onSaved: () => void; onCancel: () => void }) {
  const c = card.controls
  const [perTxn, setPerTxn] = useState(toDollars(c.per_txn_limit_minor))
  const [monthly, setMonthly] = useState(toDollars(c.monthly_limit_minor))
  const [hourCount, setHourCount] = useState(perHour(c)?.toString() ?? '')
  const [dayAmount, setDayAmount] = useState(toDollars(perDay(c)))
  const [backtest, setBacktest] = useState<BacktestReport | null>(null)
  const [testing, setTesting] = useState(false)
  const [chips, setChips] = useState<Record<string, ChipState>>(() => chipsFor(c, chipKeys(c)))
  const [error, setError] = useState<string | null>(null)
  const [saving, setSaving] = useState(false)
  const copilot = useCopilot()
  const [policy, setPolicy] = useState('')
  const [drafting, setDrafting] = useState(false)
  const [draft, setDraft] = useState<RuleDraft | null>(null)

  /** Ask the AI copilot to turn the sentence into rules, and load them into the form for review. */
  async function draftFromWords() {
    if (policy.trim().length < 3) return
    setDrafting(true)
    setError(null)
    try {
      const d = await api.draftControls(card.id, policy)
      setDraft(d)
      setPerTxn(toDollars(d.controls.per_txn_limit_minor))
      setMonthly(toDollars(d.controls.monthly_limit_minor))
      setChips(chipsFor(d.controls, chipKeys(c, d.controls)))
    } catch (err) {
      setError(err instanceof Error ? err.message : 'The AI copilot could not draft rules')
    } finally {
      setDrafting(false)
    }
  }

  /** The form as card rules, or null (with an error shown) if a field is invalid. */
  function formControls(): CardControls | null {
    const perTxnCents = toCents(perTxn)
    const monthlyCents = toCents(monthly)
    const dayCents = toCents(dayAmount)
    if (perTxnCents === 'invalid' || monthlyCents === 'invalid' || dayCents === 'invalid') {
      setError('Limits must be dollar amounts like 200 or 49.99, or left empty for no limit.')
      return null
    }
    const hour = hourCount.trim() === '' ? null : Number(hourCount)
    if (hour !== null && (!Number.isInteger(hour) || hour < 1)) {
      setError('Swipes per hour must be a whole number, or left empty for no limit.')
      return null
    }
    // Keep any other velocity windows the card has (set through the API); replace the two the form edits
    const others = (c.velocity ?? []).filter(
      (v) => !(v.window_minutes === 60 && v.max_count !== undefined) && !(v.window_minutes === 1440 && v.max_amount_minor !== undefined),
    )
    const velocity: VelocityLimit[] = [
      ...others,
      ...(hour ? [{ window_minutes: 60, max_count: hour }] : []),
      ...(dayCents ? [{ window_minutes: 1440, max_amount_minor: dayCents }] : []),
    ]
    const only = Object.keys(chips).filter((m) => chips[m] === 'only')
    const never = Object.keys(chips).filter((m) => chips[m] === 'never')
    return {
      per_txn_limit_minor: perTxnCents ?? undefined,
      monthly_limit_minor: monthlyCents ?? undefined,
      allowed_mccs: only.length ? only : undefined,
      blocked_mccs: never.length ? never : undefined,
      velocity: velocity.length ? velocity : undefined,
    }
  }

  async function act(action: (controls: CardControls) => Promise<unknown>, failure: string) {
    const controls = formControls()
    if (!controls) return
    setSaving(true)
    setError(null)
    try {
      await action(controls)
      onSaved()
    } catch (err) {
      setError(err instanceof Error ? err.message : failure)
    } finally {
      setSaving(false)
    }
  }

  async function save(e: React.FormEvent) {
    e.preventDefault()
    await act((controls) => api.setControls(card.id, controls), 'Couldn’t save the rules')
  }

  async function runBacktest() {
    const controls = formControls()
    if (!controls) return
    setTesting(true)
    setError(null)
    try {
      setBacktest(await api.backtest(card.id, controls, 30))
    } catch (err) {
      setError(err instanceof Error ? err.message : 'The backtest failed')
    } finally {
      setTesting(false)
    }
  }

  return (
    <form onSubmit={save} className="space-y-4 rounded-lg bg-paper p-4 text-sm">
      {copilot && (
        <div>
          <label className="block">
            <span className="text-ink-soft">Describe the rules in words</span>
            <textarea
              value={policy}
              onChange={(e) => setPolicy(e.target.value)}
              rows={2}
              maxLength={2000}
              placeholder="Up to $300 a month on software, no single purchase over $100"
              className="mt-1 w-full rounded-md border border-rule bg-white px-2.5 py-1.5"
            />
          </label>
          <button
            type="button"
            onClick={draftFromWords}
            disabled={drafting || policy.trim().length < 3}
            className="mt-1.5 rounded-md border border-rule bg-white px-2.5 py-1 text-xs font-semibold hover:bg-desk disabled:opacity-60"
          >
            {drafting ? 'Drafting…' : 'Draft rules with AI'}
          </button>
          {draft && (
            <div className="mt-2 rounded-md bg-desk/50 p-2.5 text-[13px]">
              <p>
                <span className="font-semibold">Draft loaded below. Check it, then save.</span> {draft.summary}
              </p>
              {draft.unsupported.length > 0 && (
                <p className="mt-1 text-held">Not enforced by this engine: {draft.unsupported.join('; ')}</p>
              )}
              {draft.assumptions.length > 0 && <p className="mt-1 text-ink-soft">Assumed: {draft.assumptions.join('; ')}</p>}
              <p className="mt-1 text-[11px] text-ink-soft" title={draft.routing.reason}>
                AI copilot: {copilotCost(draft)}
              </p>
            </div>
          )}
        </div>
      )}
      <div className="grid grid-cols-2 gap-3">
        <label className="block">
          <span className="text-ink-soft">Per purchase ($)</span>
          <input
            value={perTxn}
            onChange={(e) => setPerTxn(e.target.value)}
            inputMode="decimal"
            placeholder="No limit"
            className="mt-1 w-full rounded-md border border-rule bg-white px-2.5 py-1.5 tabular-nums"
          />
        </label>
        <label className="block">
          <span className="text-ink-soft">Per month ($)</span>
          <input
            value={monthly}
            onChange={(e) => setMonthly(e.target.value)}
            inputMode="decimal"
            placeholder="No limit"
            className="mt-1 w-full rounded-md border border-rule bg-white px-2.5 py-1.5 tabular-nums"
          />
        </label>
      </div>
      <div className="grid grid-cols-2 gap-3">
        <label className="block">
          <span className="text-ink-soft">Swipes per hour</span>
          <input
            value={hourCount}
            onChange={(e) => setHourCount(e.target.value)}
            inputMode="numeric"
            placeholder="No limit"
            className="mt-1 w-full rounded-md border border-rule bg-white px-2.5 py-1.5 tabular-nums"
          />
        </label>
        <label className="block">
          <span className="text-ink-soft">Per 24 hours ($)</span>
          <input
            value={dayAmount}
            onChange={(e) => setDayAmount(e.target.value)}
            inputMode="decimal"
            placeholder="No limit"
            className="mt-1 w-full rounded-md border border-rule bg-white px-2.5 py-1.5 tabular-nums"
          />
        </label>
      </div>
      <fieldset>
        <legend className="text-ink-soft">Categories: tap to cycle any, only, never</legend>
        <div className="mt-2 flex flex-wrap gap-1.5">
          {Object.keys(chips).map((mcc) => {
            const label = mccLabel(mcc)
            const state = chips[mcc]
            return (
              <button
                type="button"
                key={mcc}
                onClick={() => setChips((s) => ({ ...s, [mcc]: NEXT[s[mcc]] }))}
                aria-label={`${label}: ${state === 'any' ? 'any' : state === 'only' ? 'allowed only' : 'blocked'}`}
                className={`rounded-full border px-2.5 py-1 text-xs font-medium ${
                  state === 'only'
                    ? 'border-approve bg-approve text-white'
                    : state === 'never'
                      ? 'border-decline bg-white text-decline line-through'
                      : 'border-rule bg-white text-ink'
                }`}
              >
                {label}
              </button>
            )
          })}
        </div>
      </fieldset>
      {error && (
        <p role="alert" className="text-decline">
          {error}
        </p>
      )}
      {backtest && <BacktestView report={backtest} onClose={() => setBacktest(null)} />}
      <div className="flex flex-wrap gap-2">
        <button type="submit" disabled={saving} className="rounded-md bg-ink px-3 py-2 font-semibold text-paper disabled:opacity-60">
          {saving ? 'Saving…' : 'Save rules'}
        </button>
        <button
          type="button"
          onClick={runBacktest}
          disabled={testing}
          title="Replay this card's last 30 days against these rules. Changes nothing."
          className="rounded-md border border-rule bg-white px-3 py-2 font-semibold hover:bg-desk disabled:opacity-60"
        >
          {testing ? 'Replaying…' : 'Backtest 30 days'}
        </button>
        <button
          type="button"
          onClick={() => act((controls) => api.startShadow(card.id, controls), 'Couldn’t start shadow mode')}
          disabled={saving}
          title="Check these rules on every live swipe without letting them decide"
          className="rounded-md border border-rule bg-white px-3 py-2 font-semibold hover:bg-desk disabled:opacity-60"
        >
          Run in shadow
        </button>
        <button type="button" onClick={onCancel} className="rounded-md px-3 py-2 text-ink-soft hover:bg-desk">
          Cancel
        </button>
      </div>
      <p className="text-[11px] text-ink-soft">Live rules are version {card.controls_version}. Every save adds a version.</p>
    </form>
  )
}
