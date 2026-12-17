import { useEffect, useState } from 'react'
import { api, type BacktestReport, type Card, type DeclineReason, type ShadowReport } from '../lib/api'
import { DECLINE_LABELS, money } from '../lib/format'

const reasonText = (r?: DeclineReason) => (r ? (DECLINE_LABELS[r] ?? r) : '')

/** "If these rules had been live for 30 days": what a backtest found. */
export function BacktestView({ report, onClose }: { report: BacktestReport; onClose: () => void }) {
  const changed = report.newly_declined + report.newly_approved
  return (
    <div className="rounded-md bg-desk/50 p-3 text-[13px]" aria-live="polite">
      <div className="flex items-baseline justify-between gap-2">
        <p className="font-semibold">Backtest: last 30 days, {report.swipes} swipes</p>
        <button type="button" onClick={onClose} className="text-xs text-ink-soft underline">
          Close
        </button>
      </div>
      {report.swipes === 0 ? (
        <p className="mt-1 text-ink-soft">No swipes on this card yet to replay. Swipe it a few times first.</p>
      ) : changed === 0 ? (
        <p className="mt-1">These rules would have made exactly the same decisions.</p>
      ) : (
        <ul className="mt-1 space-y-0.5">
          {report.newly_declined > 0 && (
            <li className="text-decline">
              Would have declined {report.newly_declined} swipes that went through ({money(report.newly_declined_minor)}).
            </li>
          )}
          {report.newly_approved > 0 && (
            <li className="text-held">
              Would have let through {report.newly_approved} swipes that were declined ({money(report.newly_approved_minor)}).
            </li>
          )}
          <li className="text-ink-soft">
            Approved: {report.current.approved} now, {report.draft.approved} with these rules.
          </li>
        </ul>
      )}
      {report.changes.length > 0 && (
        <ul className="mt-2 max-h-44 space-y-1 overflow-auto font-receipt text-[12px]">
          {report.changes.slice(0, 12).map((c) => (
            <li key={c.authorization_id}>
              <span className="flex justify-between gap-2">
                <span className="truncate">{c.merchant_name}</span>
                <span className="tabular-nums">{money(c.amount_minor)}</span>
              </span>
              <span className={`block ${c.now_approved ? 'text-held' : 'text-decline'}`}>
                {c.now_approved ? 'now approved' : reasonText(c.now_decline_reason)}
              </span>
            </li>
          ))}
        </ul>
      )}
      <details className="mt-2 text-[11px] text-ink-soft">
        <summary className="cursor-pointer">What the replay assumes</summary>
        <ul className="mt-1 list-disc pl-4">
          {report.assumptions.map((a) => (
            <li key={a}>{a}</li>
          ))}
        </ul>
      </details>
    </div>
  )
}

/** A draft running in shadow: how it compares with the live rules so far, with promote and stop. */
export function ShadowStatus({ card, refresh }: { card: Card; refresh: () => void }) {
  const [report, setReport] = useState<ShadowReport | null>(null)
  const [busy, setBusy] = useState(false)
  const [error, setError] = useState<string | null>(null)
  const shadow = card.shadow
  const spent = card.spent_this_month_minor // re-read the report whenever the card changes

  useEffect(() => {
    if (!shadow) return
    api.shadowReport(card.id).then(setReport).catch(() => setReport(null))
  }, [card.id, shadow, spent])

  if (!shadow) return null

  async function run(action: () => Promise<unknown>) {
    setBusy(true)
    setError(null)
    try {
      await action()
      refresh()
    } catch (err) {
      setError(err instanceof Error ? err.message : 'That didn’t work')
    } finally {
      setBusy(false)
    }
  }

  return (
    <div className="rounded-md border border-dashed border-held/60 bg-paper p-3 text-[13px]">
      <p className="font-semibold">Shadow rules v{shadow.version} running</p>
      <p className="text-ink-soft">Checked on every swipe, deciding nothing. Live rules are v{card.controls_version}.</p>
      {report && (
        <p className="mt-1">
          {report.swipes === 0
            ? 'No swipes since it started. Swipe the card to compare.'
            : `${report.swipes} ${report.swipes === 1 ? 'swipe' : 'swipes'}: agreed on ${report.agreed}` +
              (report.would_decline ? `, would have declined ${report.would_decline} (${money(report.would_decline_minor)})` : '') +
              (report.would_approve ? `, would have approved ${report.would_approve} more` : '') +
              '.'}
        </p>
      )}
      {error && <p className="text-decline">{error}</p>}
      <div className="mt-2 flex gap-2">
        <button
          type="button"
          disabled={busy}
          onClick={() => run(() => api.promoteShadow(card.id))}
          className="rounded-md bg-ink px-2.5 py-1 text-xs font-semibold text-paper disabled:opacity-60"
        >
          Make it live
        </button>
        <button
          type="button"
          disabled={busy}
          onClick={() => run(() => api.stopShadow(card.id))}
          className="rounded-md px-2.5 py-1 text-xs text-ink-soft hover:bg-desk"
        >
          Stop shadow
        </button>
      </div>
    </div>
  )
}
