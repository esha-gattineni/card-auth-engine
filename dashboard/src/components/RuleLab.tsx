import { useEffect, useState } from 'react'
import { api, type Card, type ShadowReport } from '../lib/api'
import { money } from '../lib/format'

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
