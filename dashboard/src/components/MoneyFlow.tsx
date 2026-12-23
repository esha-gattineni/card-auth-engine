import { useReducedMotion } from 'motion/react'
import { forwardRef, useCallback, useImperativeHandle, useLayoutEffect, useRef, useState } from 'react'
import type { LedgerSummary, LiveMessage } from '../lib/api'
import { money } from '../lib/format'

/** Where money can move. Every coin on the map is one ledger transaction. */
type Flow = 'fund' | 'hold' | 'charge' | 'release' | 'refund' | 'front' | 'unfront' | 'pay' | 'payback' | 'credit' | 'uncredit' | 'chargeback'

const PATHS: Record<Flow, string> = {
  fund: 'M 82 84 L 224 84',
  hold: 'M 252 84 L 394 84',
  charge: 'M 422 84 L 564 84',
  release: 'M 404 72 C 384 36, 266 36, 246 72',
  refund: 'M 576 72 C 550 2, 262 2, 236 72',
  front: 'M 566 192 C 520 140, 470 86, 423 86',
  unfront: 'M 424 95 C 474 95, 522 148, 568 200',
  pay: 'M 235 142 L 235 194',
  payback: 'M 246 194 L 246 142',
  credit: 'M 359 200 C 318 186, 312 104, 253 88',
  uncredit: 'M 252 93 C 296 112, 300 200, 358 208',
  chargeback: 'M 570 93 C 515 112, 500 206, 382 206',
}

const COLORS: Record<Flow, string> = {
  fund: 'var(--color-approve)',
  hold: 'var(--color-held)',
  charge: 'var(--color-ink)',
  release: 'var(--color-cobalt)',
  refund: 'var(--color-approve)',
  front: 'var(--color-decline)',
  unfront: 'var(--color-decline)',
  pay: 'var(--color-ink)',
  payback: 'var(--color-approve)',
  credit: 'var(--color-approve)',
  uncredit: 'var(--color-decline)',
  chargeback: 'var(--color-cobalt)',
}

/** The everyday direction of money. Everything else is dashed. */
const SOLID = new Set<Flow>(['fund', 'hold', 'charge', 'pay'])

interface Coin {
  id: number
  flow: Flow
  r: number
}

export interface MoneyFlowHandle {
  push: (messages: LiveMessage[]) => void
}

/** Turns live events into coins: which edge, and how big. */
function flowsFor(m: LiveMessage): { flow: Flow; cents: number }[] {
  if (m.type === 'funding') return [{ flow: 'fund', cents: m.event.amount_minor }]
  if (m.type === 'bank_payment') {
    // Settling moves money between two accounts drawn as one circle, so it has no coin
    if (m.event.status === 'processing') return [{ flow: 'pay', cents: m.event.amount_minor }]
    if (m.event.status === 'returned') return [{ flow: 'payback', cents: m.event.amount_minor }]
    return []
  }
  if (m.type === 'dispute') {
    const taken = m.event.amount_minor - m.event.unrecovered_minor
    if (m.event.status === 'waiting_for_merchant') return [{ flow: 'credit', cents: m.event.amount_minor }]
    if (m.event.status === 'won') return [{ flow: 'chargeback', cents: m.event.amount_minor }]
    if (m.event.status === 'lost' && taken > 0) return [{ flow: 'uncredit', cents: taken }]
    return []
  }
  if (m.type !== 'swipe') return []
  const e = m.event
  switch (e.kind) {
    case 'authorization':
      return e.approved ? [{ flow: 'hold', cents: e.amount_minor }] : []
    case 'advice': {
      if (!e.approved) return []
      const fronted = e.uncovered_minor ?? 0
      const out: { flow: Flow; cents: number }[] = []
      if (e.amount_minor - fronted > 0) out.push({ flow: 'hold', cents: e.amount_minor - fronted })
      if (fronted > 0) out.push({ flow: 'front', cents: fronted })
      return out
    }
    case 'capture':
      return [{ flow: 'charge', cents: e.amount_minor }]
    case 'reversal':
    case 'expiry':
      return e.amount_minor > 0 ? [{ flow: 'release', cents: e.amount_minor }] : []
    case 'refund':
      return [{ flow: 'refund', cents: e.amount_minor }]
    default:
      return []
  }
}

const radius = (cents: number) => 3 + Math.min(5, Math.max(0, Math.log10(Math.max(cents, 100)) - 2) * 1.7)

let nextId = 1

/**
 * A live map of the ledger: the places money can be, and the paths between them.
 * When money moves, a coin travels the path. Totals come from the database.
 */
export const MoneyFlow = forwardRef<MoneyFlowHandle, { summary: LedgerSummary | null; offline: boolean }>(
  function MoneyFlow({ summary, offline }, ref) {
    const reduceMotion = useReducedMotion()
    const [coins, setCoins] = useState<Coin[]>([])

    useImperativeHandle(ref, () => ({
      push(messages) {
        if (reduceMotion) return
        const fresh = messages.flatMap(flowsFor).map(({ flow, cents }) => ({ id: nextId++, flow, r: radius(cents) }))
        if (fresh.length === 0) return
        setCoins((c) => [...c, ...fresh].slice(-36)) // a stress test shows a stream, not thousands
      },
    }))

    const done = useCallback((id: number) => setCoins((c) => c.filter((coin) => coin.id !== id)), [])
    const s = summary
    const fronted = s && s.stand_in_exposure_minor !== 0 ? -s.stand_in_exposure_minor : 0
    const bankPayments = s ? s.payments_in_transit_minor + s.external_bank_minor : 0
    const credits = s && s.dispute_credits_minor !== 0 ? -s.dispute_credits_minor : 0

    return (
      <section aria-labelledby="flow-title">
        <div className="flex flex-wrap items-baseline justify-between gap-x-4 gap-y-1 px-1 pb-2">
          <h2 id="flow-title" className="text-lg font-semibold">
            Where the money is
          </h2>
          <p className="text-sm text-ink-soft">Coins are ledger transactions as they happen. Debits always equal credits.</p>
        </div>
        <svg
          viewBox="0 0 650 262"
          className="w-full"
          role="img"
          aria-label={
            s
              ? `Top-ups ${money(-s.funding_source_minor)}, companies can spend ${money(s.companies_available_minor)}, held ${money(s.companies_held_minor)}, paid to merchants ${money(s.network_settlement_minor)}, fronted by the bank ${money(fronted)}, bank payments ${money(bankPayments)}, dispute credits ${money(credits)}`
              : 'Money flow map loading'
          }
        >
          <defs>
            <marker id="arrow" viewBox="0 0 8 8" refX="7" refY="4" markerWidth="7" markerHeight="7" orient="auto-start-reverse">
              <path d="M 0 0 L 8 4 L 0 8 z" fill="var(--color-rule)" />
            </marker>
          </defs>

          {(Object.keys(PATHS) as Flow[]).map((flow) => (
            <path
              key={flow}
              d={PATHS[flow]}
              fill="none"
              stroke={flow === 'front' || flow === 'unfront' ? (fronted > 0 || offline ? 'var(--color-decline)' : 'var(--color-rule)') : 'var(--color-rule)'}
              strokeWidth={1.5}
              strokeDasharray={SOLID.has(flow) ? undefined : '4 4'}
              markerEnd="url(#arrow)"
              opacity={flow === 'front' || flow === 'unfront' ? 0.7 : 1}
            />
          ))}

          <EdgeLabel x={155} y={76} text="top-up" />
          <EdgeLabel x={325} y={76} text="hold" />
          <EdgeLabel x={495} y={76} text="charge" />
          <EdgeLabel x={325} y={40} text="release" />
          <EdgeLabel x={410} y={13} text="refund" />
          <EdgeLabel x={468} y={172} text="stand-in" anchor="end" />

          <Node x={70} y={84} label="Top-ups" value={s ? money(-s.funding_source_minor) : '–'} />
          <Node x={240} y={84} label="Can spend" value={s ? money(s.companies_available_minor) : '–'} color="var(--color-cobalt)" />
          <Node x={410} y={84} label="Held" value={s ? money(s.companies_held_minor) : '–'} color="var(--color-held)" />
          <Node x={580} y={84} label="Paid to merchants" value={s ? money(s.network_settlement_minor) : '–'} />
          <Node
            x={580}
            y={204}
            label="Fronted by the bank"
            value={s ? money(fronted) : '–'}
            color={fronted > 0 ? 'var(--color-decline)' : 'var(--color-rule)'}
            side
          />

          <Node x={240} y={204} label="Bank payments" value={s ? money(bankPayments) : '–'} />
          <Node
            x={370}
            y={204}
            label="Dispute credits"
            value={s ? money(credits) : '–'}
            color={credits > 0 ? 'var(--color-held)' : 'var(--color-rule)'}
          />

          {coins.map((coin) => (
            <CoinDot key={coin.id} coin={coin} onDone={done} />
          ))}
        </svg>
      </section>
    )
  },
)

function Node({ x, y, label, value, color = 'var(--color-ink)', side = false }: {
  x: number
  y: number
  label: string
  value: string
  color?: string
  /** Text to the left of the dot instead of underneath. */
  side?: boolean
}) {
  const anchor = side ? 'end' : 'middle'
  const tx = side ? x - 26 : x
  return (
    <g>
      <circle cx={x} cy={y} r={9} fill="var(--color-paper)" stroke={color} strokeWidth={2.5} />
      <text x={tx} y={side ? y + 5 : y + 32} textAnchor={anchor} fontSize={15} fontWeight={700} className="fill-ink"
        style={{ fontVariantNumeric: 'tabular-nums' }}>
        {value}
      </text>
      <text x={tx} y={side ? y + 22 : y + 50} textAnchor={anchor} className="fill-ink-soft" fontSize={12}>
        {label}
      </text>
    </g>
  )
}

function EdgeLabel({ x, y, text, anchor = 'middle' }: { x: number; y: number; text: string; anchor?: 'middle' | 'start' | 'end' }) {
  return (
    <text x={x} y={y} textAnchor={anchor} fontSize={10.5} className="fill-ink-soft" fontFamily="var(--font-receipt)">
      {text}
    </text>
  )
}

function CoinDot({ coin, onDone }: { coin: Coin; onDone: (id: number) => void }) {
  const dot = useRef<SVGCircleElement>(null)
  const motion = useRef<SVGAnimateMotionElement>(null)
  useLayoutEffect(() => {
    // SMIL animations added after page load must be started by hand. Hidden until then,
    // so the coin never flashes in the corner.
    motion.current?.beginElement()
    if (dot.current) dot.current.style.opacity = '1'
    const timer = window.setTimeout(() => onDone(coin.id), 1250)
    return () => window.clearTimeout(timer)
  }, [coin.id, onDone])
  return (
    <circle ref={dot} r={coin.r} fill={COLORS[coin.flow]} stroke="var(--color-paper)" strokeWidth={1.5} style={{ opacity: 0 }}>
      <animateMotion
        ref={motion}
        dur="1.1s"
        begin="indefinite"
        fill="freeze"
        path={PATHS[coin.flow]}
        calcMode="spline"
        keyTimes="0;1"
        keySplines="0.45 0 0.2 1"
      />
    </circle>
  )
}
