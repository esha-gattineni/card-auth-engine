import { AnimatePresence, motion, useReducedMotion } from 'motion/react'
import { useState } from 'react'
import { api, type AuthorizationView, type Explanation, type RuleCheck } from '../lib/api'
import { clock, copilotCost, DECLINE_LABELS, isAgent, isPhone, mccLabel, money, ms, RULE_LABELS } from '../lib/format'
import { useCopilot } from '../lib/useCopilot'
import type { Receipt } from '../lib/useLiveFeed'

/**
 * The hero: every swipe prints a receipt at the top of the tape, the way a card
 * terminal does. Click a receipt to see every rule the engine checked.
 */
export function ReceiptTape({ receipts, connected, offline }: { receipts: Receipt[]; connected: boolean; offline: boolean }) {
  return (
    <section aria-labelledby="tape-title" className="flex min-h-0 flex-col">
      <div className="flex flex-wrap items-baseline justify-between gap-x-4 gap-y-1 px-1 pb-3">
        <h2 id="tape-title" className="text-lg font-semibold">
          Every swipe, as it's decided
        </h2>
        <p className="text-sm text-ink-soft">Newest on top. Click one to see why.</p>
      </div>

      {/* Printer slot: turns red and changes hands during an outage */}
      <div
        className={`relative z-10 flex h-6 items-center justify-center rounded-t-md font-receipt text-[11px] tracking-wide shadow-[inset_0_-3px_0_rgb(0_0_0/0.45)] transition-colors duration-500 ${
          offline ? 'bg-decline text-white' : 'bg-ink text-white/50'
        }`}
      >
        {offline ? 'printing for the card network: stand-in mode' : 'issuer engine'}
      </div>
      <div
        className="mx-2 -mt-1 flex-1 overflow-y-auto bg-paper pb-6 shadow-[0_1px_0_var(--color-rule)] lg:max-h-[calc(100vh-24rem)] lg:min-h-[28rem]"
        role="log"
        aria-live="polite"
        aria-relevant="additions"
      >
        {receipts.length === 0 ? (
          <EmptyTape connected={connected} />
        ) : (
          <ol>
            <AnimatePresence initial={false}>
              {receipts.map((r) => (
                <ReceiptItem key={r.networkId} receipt={r} />
              ))}
            </AnimatePresence>
          </ol>
        )}
      </div>
    </section>
  )
}

function EmptyTape({ connected }: { connected: boolean }) {
  return (
    <div className="px-6 py-16 text-center font-receipt text-sm text-ink-soft">
      {connected ? (
        <p>No swipes yet. Swipe a card on the left, or scan the QR code with your phone.</p>
      ) : (
        <p>Can't reach the API. Start it with `make run`, then reload this page.</p>
      )}
    </div>
  )
}

function PhoneGlyph() {
  return (
    <svg viewBox="0 0 12 18" className="inline-block h-3.5 w-2.5 align-[-2px]" aria-hidden>
      <rect x="1" y="1" width="10" height="16" rx="2" fill="none" stroke="currentColor" strokeWidth="1.6" />
      <circle cx="6" cy="14" r="1" fill="currentColor" />
    </svg>
  )
}

function Stamp({ r }: { r: Receipt }) {
  const byNetwork = r.decidedBy === 'network_stand_in'
  const tone = r.approved ? (byNetwork ? 'border-held text-held' : 'border-approve text-approve') : 'border-decline text-decline'
  return (
    <span className={`stamp inline-block border-2 px-2 py-0.5 text-[13px] font-semibold ${byNetwork ? 'border-dashed' : ''} ${tone}`}>
      {r.approved ? 'APPROVED' : 'DECLINED'}
      {byNetwork && <span className="block text-[10px] leading-3 tracking-normal">by the card network</span>}
    </span>
  )
}

function ReceiptItem({ receipt: r }: { receipt: Receipt }) {
  const reduceMotion = useReducedMotion()
  const [open, setOpen] = useState(false)
  const [rules, setRules] = useState<RuleCheck[] | null>(null)
  const [view, setView] = useState<AuthorizationView | null>(null)
  const [rulesError, setRulesError] = useState(false)
  const byNetwork = r.decidedBy === 'network_stand_in'

  async function toggle() {
    const next = !open
    setOpen(next)
    if (next && !r.waitingToSync) {
      setRulesError(false)
      try {
        const v = await api.authorization(r.id)
        setView(v)
        setRules(v.rules_evaluated)
      } catch {
        setRulesError(true)
      }
    }
  }

  const printing = r.fresh && !reduceMotion
  return (
    <motion.li
      layout={reduceMotion ? false : 'position'}
      initial={printing ? { clipPath: 'inset(0 0 100% 0)', y: -24 } : false}
      animate={{ clipPath: 'inset(0 0 0% 0)', y: 0 }}
      transition={{ duration: 0.45, ease: [0.2, 0.7, 0.2, 1] }}
      className="font-receipt text-[13px] leading-5"
    >
      <button
        type="button"
        onClick={toggle}
        aria-expanded={open}
        className="block w-full px-6 pt-4 pb-3 text-left hover:bg-desk/30"
      >
        {isAgent(r.networkId) && (
          <p className="mb-1.5 inline-flex items-center gap-1.5 rounded-sm bg-ink px-1.5 py-0.5 font-sans text-[11px] font-semibold text-paper">
            Bought by an AI agent
          </p>
        )}
        {isPhone(r.networkId) && (
          <p className="mb-1.5 inline-flex items-center gap-1.5 rounded-sm bg-cobalt px-1.5 py-0.5 font-sans text-[11px] font-semibold text-white">
            <PhoneGlyph /> Tapped on a phone
          </p>
        )}
        <div className="flex items-baseline justify-between gap-4">
          <span className="truncate font-semibold uppercase">{r.merchant}</span>
          <span className="shrink-0 text-[15px] font-semibold tabular-nums">{money(r.amount, r.currency)}</span>
        </div>
        <div className="flex justify-between gap-4 text-ink-soft">
          <span>
            {mccLabel(r.mcc)} ({r.mcc})
          </span>
          <span className="tabular-nums">{clock(r.at)}</span>
        </div>
        <div className="truncate text-ink-soft">
          {[r.cardLast4 && `Card ending ${r.cardLast4}`, r.cardholder].filter(Boolean).join(', ')}
        </div>

        <div className="mt-3 flex items-center justify-between gap-3">
          <Stamp r={r} />
          <span className="text-right text-ink-soft tabular-nums">
            {byNetwork ? (r.waitingToSync ? 'engine offline' : 'network decided') : `decided in ${ms(r.decisionMs)}`}
          </span>
        </div>

        {!r.approved && r.declineReason && !byNetwork && <p className="mt-2 text-decline">{DECLINE_LABELS[r.declineReason]}</p>}
        {r.approved && !byNetwork && r.availableAfter !== undefined && (
          <p className="mt-2 text-ink-soft">
            <span className="text-held">Held {money(r.amount, r.currency)}</span>, leaving{' '}
            {money(r.availableAfter, r.currency)} to spend.
          </p>
        )}

        {byNetwork && <StandInLines r={r} />}

        {r.afterwards.map((line, i) => (
          <p key={i} className="text-ink">
            {line}
          </p>
        ))}
        {r.duplicates > 0 && (
          <p className="mt-1 text-cobalt">
            Sent again {r.duplicates === 1 ? 'once' : `${r.duplicates} times`}: same answer, no second hold.
          </p>
        )}
      </button>

      <AnimatePresence initial={false}>
        {open && (
          <motion.div
            initial={reduceMotion ? false : { height: 0, opacity: 0 }}
            animate={{ height: 'auto', opacity: 1 }}
            exit={reduceMotion ? undefined : { height: 0, opacity: 0 }}
            className="overflow-hidden"
          >
            {r.waitingToSync ? (
              <p className="mx-6 mb-4 border-t border-dashed border-rule pt-3 text-ink-soft">
                The engine hasn't seen this swipe yet. Its rules run when it comes back online.
              </p>
            ) : (
              <>
                <RuleList rules={rules} error={rulesError} />
                {view && <VersionLines view={view} />}
                <ExplainBox authorizationId={r.id} />
              </>
            )}
          </motion.div>
        )}
      </AnimatePresence>
      <div className="perforation" aria-hidden />
    </motion.li>
  )
}

/** Which version of the card's rules decided, and what a shadow draft would have said. */
function VersionLines({ view }: { view: AuthorizationView }) {
  if (view.controls_version === undefined && view.shadow_version === undefined) return null
  const disagrees = view.shadow_version !== undefined && view.shadow_approved !== view.approved
  return (
    <div className="mx-6 mb-3 space-y-0.5 text-[12px] text-ink-soft">
      {view.controls_version !== undefined && <p>Decided by rules version {view.controls_version}.</p>}
      {view.shadow_version !== undefined && (
        <p className={disagrees ? 'font-semibold text-held' : undefined}>
          Shadow draft v{view.shadow_version} would have{' '}
          {view.shadow_approved
            ? 'approved'
            : `declined: ${DECLINE_LABELS[view.shadow_decline_reason!] ?? view.shadow_decline_reason}`}
          {disagrees ? ' (disagrees)' : ''}.
        </p>
      )}
    </div>
  )
}

function StandInLines({ r }: { r: Receipt }) {
  if (r.waitingToSync) {
    return (
      <p className="mt-2 text-held">
        Decided by the network's backup rules. Waiting for the engine to come back
        <span className="motion-safe:animate-pulse">…</span>
      </p>
    )
  }
  const agrees = r.engineWouldApprove === r.approved
  return (
    <div className="mt-2">
      {agrees ? (
        <p className="text-approve">Synced: the engine agrees.</p>
      ) : r.engineWouldApprove ? (
        <p className="text-decline">Synced: the engine would have approved this. A lost sale.</p>
      ) : (
        <p className="text-decline">
          Synced: the engine would have declined this
          {r.engineDeclineReason ? `: ${DECLINE_LABELS[r.engineDeclineReason].toLowerCase()}` : ''}. Honoured anyway.
        </p>
      )}
      {r.uncovered > 0 && (
        <p className="text-decline">The company was {money(r.uncovered, r.currency)} short. The bank fronted it.</p>
      )}
    </div>
  )
}

/** Asks the AI copilot to explain this decision in plain words. Only shown when it's configured. */
function ExplainBox({ authorizationId }: { authorizationId: string }) {
  const enabled = useCopilot()
  const [state, setState] = useState<
    { kind: 'idle' } | { kind: 'loading' } | { kind: 'done'; e: Explanation } | { kind: 'error'; message: string }
  >({ kind: 'idle' })
  if (!enabled) return null

  async function explain() {
    setState({ kind: 'loading' })
    try {
      setState({ kind: 'done', e: await api.explain(authorizationId) })
    } catch (err) {
      setState({ kind: 'error', message: err instanceof Error ? err.message : 'The copilot could not answer' })
    }
  }

  if (state.kind === 'idle' || state.kind === 'loading') {
    return (
      <div className="mx-6 mb-4">
        <button
          type="button"
          onClick={explain}
          disabled={state.kind === 'loading'}
          className="rounded-md border border-rule bg-white px-2.5 py-1 font-sans text-xs font-semibold hover:bg-desk disabled:opacity-60"
        >
          {state.kind === 'loading' ? 'Asking the AI copilot…' : 'Explain in plain words'}
        </button>
      </div>
    )
  }
  if (state.kind === 'error') return <p className="mx-6 mb-4 font-sans text-xs text-decline">{state.message}</p>
  const { e } = state
  return (
    <div className="mx-6 mb-4 rounded-md bg-desk/50 p-3 font-sans text-[13px]">
      <p className="font-semibold">{e.headline}</p>
      <p className="mt-1">{e.explanation}</p>
      {e.next_steps.length > 0 && (
        <ul className="mt-1.5 list-disc pl-5">
          {e.next_steps.map((step) => (
            <li key={step}>{step}</li>
          ))}
        </ul>
      )}
      <p className="mt-2 text-[11px] text-ink-soft" title={e.routing.reason}>
        AI copilot: {copilotCost(e)}
      </p>
    </div>
  )
}

function RuleList({ rules, error }: { rules: RuleCheck[] | null; error: boolean }) {
  if (error) return <p className="px-6 pb-3 text-decline">Couldn't load the rules for this swipe.</p>
  if (!rules) return <p className="px-6 pb-3 text-ink-soft">Loading rules…</p>
  return (
    <div className="mx-6 mb-4 border-t border-dashed border-rule pt-3">
      <p className="mb-2 text-ink-soft">Rules checked, in order. The engine stops at the first failure.</p>
      <ul className="space-y-1.5">
        {rules.map((rule) => (
          <li key={rule.rule} className="grid grid-cols-[1.25rem_1fr] gap-x-1">
            <span aria-hidden className={rule.passed ? 'text-approve' : 'text-decline'}>
              {rule.passed ? '✓' : '✗'}
            </span>
            <span>
              <span className="font-semibold">{RULE_LABELS[rule.rule] ?? rule.rule}</span>
              <span className="sr-only">{rule.passed ? ' passed' : ' failed'}</span>
              {rule.detail && <span className="block text-ink-soft">{rule.detail}</span>}
            </span>
          </li>
        ))}
      </ul>
    </div>
  )
}
