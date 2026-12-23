import { AnimatePresence, motion, useReducedMotion } from 'motion/react'
import { useEffect, useState } from 'react'
import type { EngineStatus, Reconciliation } from '../lib/api'
import { DECLINE_LABELS, mccLabel, money } from '../lib/format'

function useElapsed(since?: string) {
  const [now, setNow] = useState(() => Date.now())
  useEffect(() => {
    if (!since) return
    const timer = window.setInterval(() => setNow(Date.now()), 1000)
    return () => window.clearInterval(timer)
  }, [since])
  if (!since) return ''
  const seconds = Math.max(0, Math.floor((now - new Date(since).getTime()) / 1000))
  return `${Math.floor(seconds / 60)}:${String(seconds % 60).padStart(2, '0')}`
}

export function duration(from?: string, to?: string) {
  if (!from || !to) return ''
  const seconds = Math.max(0, Math.round((new Date(to).getTime() - new Date(from).getTime()) / 1000))
  return seconds < 60 ? `${seconds} seconds` : `${Math.floor(seconds / 60)} min ${seconds % 60} s`
}

/** The header switch: take the engine down, or bring it back. */
export function EngineSwitch({ engine, busy, onToggle }: { engine: EngineStatus | null; busy: boolean; onToggle: () => void }) {
  if (!engine) return null
  const online = engine.online
  return (
    <button
      onClick={onToggle}
      disabled={busy}
      aria-pressed={!online}
      className={`group flex items-center gap-3 rounded-full py-1.5 pr-4 pl-1.5 text-sm font-semibold transition-colors disabled:opacity-60 ${
        online ? 'bg-paper text-ink hover:bg-white' : 'bg-decline text-white hover:bg-[#9a1f18]'
      }`}
    >
      <span className={`grid size-7 place-items-center rounded-full ${online ? 'bg-approve' : 'bg-white/20'}`} aria-hidden>
        <span className={`size-2.5 rounded-full ${online ? 'bg-white' : 'bg-white motion-safe:animate-pulse'}`} />
      </span>
      {busy ? (online ? 'Taking it down…' : 'Catching up…') : online ? 'Engine online: take it down' : 'Engine offline: bring it back'}
    </button>
  )
}

/** Full-width band while the engine is down. */
export function OutageBanner({ engine, busy, onRecover }: { engine: EngineStatus | null; busy: boolean; onRecover?: () => void }) {
  const reduceMotion = useReducedMotion()
  const elapsed = useElapsed(engine?.online === false ? engine.offline_since : undefined)
  const blocked = engine?.stand_in_blocked_mccs.map(mccLabel).join(' or ').toLowerCase() || 'nothing'
  return (
    <AnimatePresence initial={false}>
      {engine && !engine.online && (
        <motion.div
          role="alert"
          initial={reduceMotion ? false : { height: 0, opacity: 0 }}
          animate={{ height: 'auto', opacity: 1 }}
          exit={reduceMotion ? undefined : { height: 0, opacity: 0 }}
          className="overflow-hidden"
        >
          <div className="outage-band mb-6 flex flex-col gap-4 rounded-lg px-5 py-4 text-white sm:flex-row sm:items-center sm:justify-between">
            <div>
              <p className="text-lg font-bold">Your engine has been down for {elapsed}.</p>
              <p className="mt-0.5 max-w-[70ch] text-white/90">
                The card network is deciding for you with its backup rules: anything up to{' '}
                {money(engine.stand_in_limit_minor)}, never {blocked}. It can't see card rules or balances.{' '}
                <strong className="tabular-nums">
                  {engine.queued_advices} {engine.queued_advices === 1 ? 'decision' : 'decisions'} waiting to sync.
                </strong>
              </p>
            </div>
            {onRecover && (
              <button
                onClick={onRecover}
                disabled={busy}
                className="shrink-0 rounded-md bg-white px-4 py-2.5 text-sm font-bold text-decline hover:bg-paper disabled:opacity-70"
              >
                {busy ? 'Catching up…' : 'Bring the engine back'}
              </button>
            )}
          </div>
        </motion.div>
      )}
    </AnimatePresence>
  )
}

/** The catch-up report, printed like a long receipt. */
export function CatchUpReport({ report, onDismiss }: { report: Reconciliation; onDismiss: () => void }) {
  const reasons = Object.entries(report.would_have_declined_for)
  const shown = report.mismatches.slice(0, 6)
  return (
    <section aria-labelledby="catchup-title" className="mb-6 bg-paper font-receipt text-[13px] leading-5 shadow-[0_1px_0_var(--color-rule)]">
      <div className="h-2 bg-ink" aria-hidden />
      <div className="px-6 pt-4 pb-5">
        <div className="flex items-start justify-between gap-4">
          <div>
            <h2 id="catchup-title" className="font-sans text-lg font-semibold">
              Back online. Caught up on {report.synced} {report.synced === 1 ? 'decision' : 'decisions'}.
            </h2>
            <p className="text-ink-soft">
              Made by the card network while the engine was down
              {report.offline_since ? ` for ${duration(report.offline_since, report.synced_at)}` : ''}.
            </p>
          </div>
          <button onClick={onDismiss} className="shrink-0 rounded px-2 py-1 font-sans text-sm text-ink-soft hover:bg-desk">
            Dismiss
          </button>
        </div>

        <dl className="mt-4 grid grid-cols-2 gap-x-6 gap-y-1 sm:grid-cols-3">
          <Row label="Network approved" value={report.approved_by_network} />
          <Row label="Network declined" value={report.declined_by_network} />
          <Row label="Engine agrees" value={report.engine_agreed} tone="approve" />
          <Row label="Would have declined" value={report.engine_would_have_declined} tone="decline" />
          <Row label="Would have approved" value={report.engine_would_have_approved} />
          <Row label="Bank fronted" value={money(report.fronted_minor)} tone={report.fronted_minor > 0 ? 'decline' : undefined} />
        </dl>

        {reasons.length > 0 && (
          <p className="mt-3 text-ink-soft">
            Would have declined because:{' '}
            {reasons.map(([r, n]) => `${DECLINE_LABELS[r as keyof typeof DECLINE_LABELS]?.toLowerCase() ?? r} (${n})`).join(', ')}.
          </p>
        )}

        {shown.length > 0 && (
          <ul className="mt-4 divide-y divide-dashed divide-rule border-t border-dashed border-rule">
            {shown.map((m) => (
              <li key={m.network_auth_id} className="py-2">
                <div className="flex justify-between gap-4">
                  <span className="truncate font-semibold uppercase">{m.merchant_name}</span>
                  <span className="tabular-nums">{money(m.amount_minor)}</span>
                </div>
                <p className="text-ink-soft">
                  Card ending {m.card_last4}. Network {m.network_approved ? 'approved' : 'declined'}; engine would have{' '}
                  {m.engine_would_approve ? (
                    <span className="text-approve">approved</span>
                  ) : (
                    <span className="text-decline">
                      declined: {m.engine_decline_reason ? DECLINE_LABELS[m.engine_decline_reason].toLowerCase() : 'unknown'}
                    </span>
                  )}
                  .{m.uncovered_minor > 0 && ` Bank fronted ${money(m.uncovered_minor)}.`}
                </p>
              </li>
            ))}
          </ul>
        )}
        {report.mismatches.length > shown.length && (
          <p className="mt-2 text-ink-soft">and {report.mismatches.length - shown.length} more disagreements.</p>
        )}
        {report.synced > 0 && report.mismatches.length === 0 && (
          <p className="mt-3 text-approve">The engine agrees with every decision the network made.</p>
        )}
      </div>
      <div className="perforation" aria-hidden />
    </section>
  )
}

function Row({ label, value, tone }: { label: string; value: number | string; tone?: 'approve' | 'decline' }) {
  return (
    <div className="flex justify-between gap-3 py-0.5">
      <dt className="text-ink-soft">{label}</dt>
      <dd className={`font-semibold tabular-nums ${tone === 'approve' ? 'text-approve' : tone === 'decline' ? 'text-decline' : ''}`}>
        {value}
      </dd>
    </div>
  )
}
