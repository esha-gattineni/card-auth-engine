import type { DeclineReason } from './api'

const usd = new Intl.NumberFormat('en-US', { style: 'currency', currency: 'USD' })

export function money(cents: number, currency = 'USD') {
  if (currency === 'USD') return usd.format(cents / 100)
  return new Intl.NumberFormat('en-US', { style: 'currency', currency }).format(cents / 100)
}

export function ms(value: number | undefined) {
  if (value === undefined || value === null) return ''
  return value < 10 ? `${value.toFixed(1)} ms` : `${Math.round(value)} ms`
}

/** "$12.50" typed by a person, as cents. Undefined if it isn't a positive amount. */
export function toCents(text: string) {
  const t = text.trim().replace(/[$,]/g, '')
  if (!/^\d{1,9}(\.\d{1,2})?$/.test(t)) return undefined
  const cents = Math.round(Number(t) * 100)
  return cents > 0 ? cents : undefined
}

export function day(iso: string) {
  return new Date(iso).toLocaleDateString('en-US', { month: 'short', day: 'numeric' })
}

export function clock(iso: string) {
  return new Date(iso).toLocaleTimeString('en-US', { hour12: false })
}

export const DECLINE_LABELS: Record<DeclineReason, string> = {
  card_frozen: 'Card is frozen',
  card_closed: 'Card is closed',
  currency_not_supported: 'Currency not supported',
  merchant_category_blocked: 'Merchant category not allowed',
  over_transaction_limit: 'Over the per-purchase limit',
  over_monthly_limit: 'Over the monthly limit',
  velocity_limit: 'Too much, too fast (velocity limit)',
  suspected_card_testing: 'Looks like card testing',
  insufficient_funds: 'Not enough money in the account',
  stand_in_declined: 'Declined by the network (engine offline)',
  outside_agent_mandate: "Outside the agent's mandate",
}

/** Merchant category codes the simulator uses. */
export const MCC_LABELS: Record<string, string> = {
  '5817': 'Digital goods',
  '5734': 'Software',
  '4511': 'Airlines',
  '7011': 'Hotels',
  '5812': 'Restaurants',
  '4121': 'Rideshare',
  '5411': 'Grocery',
  '5813': 'Bars',
  '7995': 'Gambling',
}

export const mccLabel = (mcc: string) => MCC_LABELS[mcc] ?? `Category ${mcc}`

export const RULE_LABELS: Record<string, string> = {
  card_active: 'Card is usable',
  currency_supported: 'Currency',
  category_not_blocked: 'Blocked categories',
  category_allowed: 'Allowed categories',
  per_purchase_limit: 'Per-purchase limit',
  monthly_limit: 'Monthly limit',
  sufficient_funds: 'Money available',
  stand_in: 'Card network stand-in',
  agent_mandate_active: 'Agent mandate still valid',
  agent_single_use: 'Single-use agent card',
  agent_merchant_allowed: "Agent's allowed merchants",
  agent_intent: 'AI check: fits the mandate',
  agent_budget: "Agent's total budget",
  agent_human_approval: 'Approved by a person',
  velocity_limit: 'Velocity limit',
  card_testing: 'Card-testing check',
}

/** "5 swipes per 10 minutes", "$1,000.00 per 1 day". */
export function velocityText(v: { window_minutes: number; max_count?: number; max_amount_minor?: number }) {
  const m = v.window_minutes
  const window = m % 1440 === 0 ? (m === 1440 ? 'day' : `${m / 1440} days`) : m % 60 === 0 ? (m === 60 ? 'hour' : `${m / 60} hours`) : `${m} minutes`
  const parts = [v.max_count !== undefined && `${v.max_count} swipes`, v.max_amount_minor !== undefined && money(v.max_amount_minor)]
  return `${parts.filter(Boolean).join(' and ')} per ${window}`
}

/** "claude · $0.0002 · 420 ms": which model the copilot used and what it cost. */
export function copilotCost(meta: { model_used: string; usage: { cost_usd?: number; latency_ms: number } }) {
  const cost = meta.usage.cost_usd
  const costText = cost === undefined || cost === null ? 'cost unknown' : `$${cost < 0.01 ? cost.toFixed(4) : cost.toFixed(2)}`
  return `${meta.model_used} · ${costText} · ${Math.round(meta.usage.latency_ms)} ms`
}

/** Agent purchases have network ids starting with agent_. */
export const isAgent = (networkId?: string) => Boolean(networkId?.startsWith('agent_'))

/** Payments made from the phone terminal page have network ids starting with tap_. */
export const isPhone = (networkId?: string) => Boolean(networkId?.startsWith('tap_'))
