import { useEffect, useState } from 'react'
import { api, type AttackResult, type RiskAlert } from '../lib/api'
import { clock } from '../lib/format'
import { useSession } from '../lib/session'

function alertTitle(a: RiskAlert): string {
  switch (a.action) {
    case 'card_frozen':
      return `Card ${a.card_last4 ?? ''} frozen`
    case 'merchant_blocked':
      return `${a.merchant_name} blocked`
    case 'payment_refused':
      return 'Reused payment ID refused'
    case 'advice_not_recorded':
      return 'Reused payment ID needs review'
  }
}

/**
 * Card-testing alerts, plus payment IDs that came back with a different payment. The engine watches for bursts of tiny swipes: on one card it freezes the
 * card, across many cards at one merchant it blocks tiny swipes there for a while.
 */
export function RiskPanel({ version, refresh }: { version: number; refresh: () => void }) {
  const [alerts, setAlerts] = useState<RiskAlert[]>([])
  const [busy, setBusy] = useState(false)
  const [result, setResult] = useState<AttackResult | null>(null)
  const [error, setError] = useState<string | null>(null)
  const { runsDemo } = useSession()

  useEffect(() => {
    api.riskAlerts().then(setAlerts).catch(() => {})
  }, [version])

  async function attack() {
    setBusy(true)
    setError(null)
    try {
      setResult(await api.cardTestingAttack())
      refresh()
    } catch (err) {
      setError(err instanceof Error ? err.message : 'The attack simulation failed')
    } finally {
      setBusy(false)
    }
  }

  return (
    <section aria-label="Fraud alerts" className="border-t border-rule pt-6">
      <h2 className="text-lg font-semibold">Card-testing defence</h2>
      <p className="mt-1 text-sm text-ink-soft">
        Fraudsters check stolen card numbers with tiny purchases. The engine spots the burst, freezes the card and blocks
        the merchant used for testing.
      </p>
      {runsDemo && (
        <button
          type="button"
          onClick={attack}
          disabled={busy}
          className="mt-3 rounded-md bg-decline px-3 py-2 text-sm font-semibold text-white disabled:opacity-60"
        >
          {busy ? 'Attacking…' : 'Simulate a card-testing attack'}
        </button>
      )}
      {error && <p className="mt-2 text-sm text-decline">{error}</p>}
      {result && (
        <p className="mt-2 text-sm" aria-live="polite">
          {result.attempts} tiny swipes from a leaked batch: {result.approved} got through before the pattern was clear,{' '}
          {result.declined_for_card_testing} declined as card testing, {result.cards_frozen} card frozen.
        </p>
      )}
      <ul className="mt-4 space-y-2 text-sm">
        {alerts.length === 0 && <li className="text-ink-soft">No alerts yet.</li>}
        {alerts.slice(0, 6).map((a) => (
          <li key={a.id} className="rounded-md bg-paper p-2.5">
            <p className="flex justify-between gap-2 font-semibold">
              <span>{alertTitle(a)}</span>
              <span className="font-normal text-ink-soft tabular-nums">{clock(a.created_at)}</span>
            </p>
            <p className="text-ink-soft">{a.detail}</p>
            {a.network_auth_id && <p className="break-all text-ink-soft">Payment ID: {a.network_auth_id}</p>}
          </li>
        ))}
      </ul>
    </section>
  )
}
