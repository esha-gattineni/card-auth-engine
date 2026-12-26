// Talks to the Java API. All amounts are integer cents (`*_minor`), JSON is snake_case.
// In development Vite proxies these paths to :8080. In production set VITE_API_URL.
import { signedOut, token, type DemoUser, type Session } from './session'
import { uuid } from './uuid'

export const API_URL: string = import.meta.env.VITE_API_URL ?? ''

export type DeclineReason =
  | 'card_frozen'
  | 'card_closed'
  | 'currency_not_supported'
  | 'merchant_category_blocked'
  | 'over_transaction_limit'
  | 'over_monthly_limit'
  | 'velocity_limit'
  | 'suspected_card_testing'
  | 'insufficient_funds'
  | 'stand_in_declined'
  | 'outside_agent_mandate'

export type AuthStatus = 'approved' | 'declined' | 'partially_captured' | 'captured' | 'reversed' | 'expired'
export type CardStatus = 'active' | 'frozen' | 'closed'
export type DecidedBy = 'issuer' | 'network_stand_in'

export interface CompanySummary {
  id: string
  name: string
  available_minor: number
  held_minor: number
  currency: string
}

/** At most max_count approved swipes, and at most max_amount_minor, in any rolling window. */
export interface VelocityLimit {
  window_minutes: number
  max_count?: number
  max_amount_minor?: number
}

export interface CardControls {
  per_txn_limit_minor?: number
  monthly_limit_minor?: number
  allowed_mccs?: string[]
  blocked_mccs?: string[]
  velocity?: VelocityLimit[]
}

/** A draft of a card's rules running in shadow: checked on every swipe, deciding nothing. */
export interface ShadowRules {
  controls: CardControls
  version: number
  started_at: string
}

export interface Card {
  id: string
  company_id: string
  cardholder_name: string
  last4: string
  status: CardStatus
  controls: CardControls
  controls_version: number
  shadow?: ShadowRules
  spent_this_month_minor: number
}

export interface ControlsVersion {
  version: number
  kind: 'live' | 'shadow'
  controls: CardControls
  note?: string
  created_at: string
}

export interface ShadowChange {
  authorization_id: string
  at: string
  merchant_name: string
  amount_minor: number
  live_approved: boolean
  live_decline_reason?: DeclineReason
  shadow_approved: boolean
  shadow_decline_reason?: DeclineReason
}

export interface ShadowReport {
  version: number
  started_at: string
  swipes: number
  agreed: number
  would_decline: number
  would_decline_minor: number
  would_approve: number
  would_approve_minor: number
  draft_declines_by_reason: Partial<Record<DeclineReason, number>>
  changes: ShadowChange[]
}

export interface RiskAlert {
  id: string
  kind: 'card_testing_card' | 'card_testing_merchant' | 'payment_id_reused'
  card_id?: string
  card_last4?: string
  cardholder_name?: string
  company_id?: string
  merchant_name?: string
  detail: string
  action: 'card_frozen' | 'merchant_blocked' | 'payment_refused' | 'advice_not_recorded'
  network_auth_id?: string
  created_at: string
}

export interface AttackResult {
  merchant_name: string
  attempts: number
  approved: number
  declined_for_card_testing: number
  cards_frozen: number
}

export interface RuleCheck {
  rule: string
  passed: boolean
  detail?: string
}

export interface AuthorizationView {
  id: string
  network_auth_id: string
  card_id: string
  card_last4: string
  cardholder_name: string
  company_id: string
  amount_minor: number
  currency: string
  merchant_name: string
  mcc: string
  approved: boolean
  status: AuthStatus
  decline_reason?: DeclineReason
  held_minor: number
  captured_minor: number
  refunded_minor: number
  rules_evaluated: RuleCheck[]
  decision_ms?: number
  available_after_minor?: number
  decided_by: DecidedBy
  engine_would_approve?: boolean
  engine_decline_reason?: DeclineReason
  uncovered_minor: number
  created_at: string
  controls_version?: number
  shadow_version?: number
  shadow_approved?: boolean
  shadow_decline_reason?: DeclineReason
}

/** Pushed over /events for every decision and every change after it. */
export interface SwipeEvent {
  kind: 'authorization' | 'duplicate' | 'capture' | 'reversal' | 'refund' | 'expiry' | 'stand_in' | 'advice'
  authorization_id?: string
  network_id: string
  card_id: string
  card_last4?: string
  cardholder_name?: string
  company_id?: string
  merchant_name: string
  mcc: string
  amount_minor: number
  currency: string
  approved?: boolean
  decline_reason?: DeclineReason
  status?: AuthStatus
  decision_ms?: number
  available_after_minor?: number
  at: string
  decided_by?: DecidedBy
  engine_would_approve?: boolean
  engine_decline_reason?: DeclineReason
  uncovered_minor?: number
}

export interface FundingEvent {
  company_id: string
  company_name: string
  amount_minor: number
  available_after_minor: number
}

export interface Mismatch {
  authorization_id: string
  network_auth_id: string
  merchant_name: string
  amount_minor: number
  card_last4: string
  cardholder_name: string
  network_approved: boolean
  engine_would_approve: boolean
  engine_decline_reason?: DeclineReason
  uncovered_minor: number
}

export interface Reconciliation {
  offline_since?: string
  synced_at: string
  synced: number
  approved_by_network: number
  declined_by_network: number
  engine_agreed: number
  engine_would_have_declined: number
  engine_would_have_approved: number
  fronted_minor: number
  would_have_declined_for: Record<string, number>
  mismatches: Mismatch[]
  failed: number
}

export interface EngineStatus {
  online: boolean
  offline_since?: string
  queued_advices: number
  stand_in_limit_minor: number
  stand_in_blocked_mccs: string[]
  last_reconciliation?: Reconciliation
}

export interface LedgerSummary {
  funding_source_minor: number
  companies_available_minor: number
  companies_held_minor: number
  network_settlement_minor: number
  stand_in_exposure_minor: number
}

export type DiscrepancyKind =
  | 'missing_clearing'
  | 'unmatched_presentment'
  | 'duplicate_presentment'
  | 'amount_mismatch'
  | 'reversal_clearing_conflict'

/** Something the network's clearing file and our books disagree on. */
export interface Discrepancy {
  id: string
  kind: DiscrepancyKind
  clearing_id?: string
  network_auth_id: string
  /** Missing for a payment we never saw */
  merchant_name?: string
  approved_minor?: number
  presented_minor?: number
  booked_minor: number
  explanation: string
  can_correct_books: boolean
  resolved_by?: string
  resolution_note?: string
  resolved_at?: string
  books_action?: 'none' | 'hold_released' | 'charge_recorded' | 'charge_corrected'
  correction_minor?: number
  ledger_transaction_ids: string[]
}

/** The AI investigator's answer about one discrepancy. Advice only. */
export interface Investigation {
  id: string
  discrepancy_id: string
  cause: string
  summary: string
  evidence: { id: string; says: string }[]
  recommendation: 'correct_books' | 'ask_network' | 'note_only' | 'person_must_look'
}

/** One clearing file compared with our books. */
export interface ReconciliationRun {
  id: string
  business_date: string
  cutoff: string
  presentments: number
  presented_minor: number
  matched: number
  open_discrepancies: number
  created_at: string
  discrepancies?: Discrepancy[]
}

export interface AuthorizationResponse {
  authorization_id: string
  approved: boolean
  decline_reason?: DeclineReason
  available_after_minor: number
  decision_ms: number
}

export interface DoubleSwipeResult {
  first: AuthorizationResponse
  second: AuthorizationResponse
  same_answer: boolean
  authorizations_created: number
}

export interface SimulatedSwipe {
  response?: AuthorizationResponse
  stand_in?: { approved: boolean; reason?: string; queued_advices: number }
}

export interface LedgerHealth {
  balanced: boolean
  no_overdrafts: boolean
  cached_balances_match: boolean
  transactions: number
  healthy: boolean
}

export interface StressResult {
  sent: number
  approved: number
  declined: number
  errors: number
  duplicates_sent: number
  duplicates_all_got_same_answer: boolean
  unique_swipes: number
  authorizations_created: number
  decline_reasons: Record<string, number>
  p50_ms: number
  p99_ms: number
  max_ms: number
  elapsed_ms: number
  swipes_per_second: number
  ledger: LedgerHealth
}

export interface TerminalCard {
  id: string
  last4: string
  cardholder_name: string
  company_name: string
  status: CardStatus
}

export interface TapResult {
  approved: boolean
  decided_by: DecidedBy
  decline_reason?: DeclineReason
  stand_in_reason?: string
  authorization_id?: string
  available_after_minor?: number
  decision_ms?: number
}

export class ApiError extends Error {
  constructor(message: string, readonly status: number) {
    super(message)
  }
}

async function call(path: string, init?: RequestInit): Promise<Response> {
  const sentToken = token()
  const res = await fetch(API_URL + path, {
    ...init,
    headers: {
      'Content-Type': 'application/json',
      ...(sentToken ? { Authorization: `Bearer ${sentToken}` } : {}),
      ...(init?.headers ?? {}),
    },
  })
  if (res.status === 401) signedOut(sentToken)
  if (!res.ok) {
    let message = `Request failed (${res.status})`
    try {
      const body = await res.json()
      message = body?.error?.message ?? message
    } catch {
      // not JSON; keep the generic message
    }
    throw new ApiError(message, res.status)
  }
  return res
}

async function request<T>(path: string, init?: RequestInit): Promise<T> {
  return (await call(path, init)).json() as Promise<T>
}

const send = <T>(method: string, path: string, body?: unknown, headers?: Record<string, string>) =>
  request<T>(path, { method, body: body === undefined ? undefined : JSON.stringify(body), headers })

export const api = {
  demoUsers: () => request<DemoUser[]>('/auth/demo-users'),
  demoLogin: (email: string) => send<Session>('POST', '/auth/demo-login', { email }),
  login: (email: string, password: string) => send<Session>('POST', '/auth/login', { email, password }),
  logout: () => call('/auth/logout', { method: 'POST' }),
  companies: () => request<CompanySummary[]>('/companies'),
  cards: (companyId: string) => request<Card[]>(`/companies/${companyId}/cards`),
  recent: (limit = 40) => request<AuthorizationView[]>(`/authorizations?limit=${limit}`),
  authorization: (id: string) => request<AuthorizationView>(`/authorizations/${id}`),
  topUp: (companyId: string, cents: number) =>
    send('POST', `/companies/${companyId}/fund`, { amount_minor: cents }, { 'Idempotency-Key': uuid() }),
  setCardStatus: (cardId: string, status: CardStatus) => send<Card>('PATCH', `/cards/${cardId}`, { status }),
  setControls: (cardId: string, controls: CardControls) => send<Card>('PUT', `/cards/${cardId}/controls`, controls),
  swipe: (cardId?: string) => send<SimulatedSwipe>('POST', '/simulator/swipes', cardId ? { card_id: cardId } : {}),
  doubleSwipe: (cardId: string) => send<DoubleSwipeResult>('POST', '/simulator/double-swipes', { card_id: cardId }),
  stress: (count: number) => send<StressResult>('POST', '/simulator/stress', { count, concurrency: 16 }),
  autoTraffic: () => request<{ enabled: boolean }>('/simulator/auto'),
  setAutoTraffic: (enabled: boolean) => send<{ enabled: boolean }>('PUT', '/simulator/auto', { enabled }),
  engine: () => request<EngineStatus>('/engine/status'),
  setEngine: (online: boolean) => send<EngineStatus>('PUT', '/engine/status', { online }),
  ledgerSummary: () => request<LedgerSummary>('/ledger/accounts'),
  terminalCards: () => request<TerminalCard[]>('/terminal/cards'),
  terminalAddress: () => request<{ addresses: string[] }>('/terminal/address'),
  tap: (cardId: string, cents: number, merchant: { name: string; mcc: string }) =>
    send<TapResult>('POST', '/terminal/payments', { card_id: cardId, amount_minor: cents, merchant }),
  startShadow: (cardId: string, controls: CardControls) => send<Card>('PUT', `/cards/${cardId}/shadow-controls`, controls),
  stopShadow: (cardId: string) => send<Card>('DELETE', `/cards/${cardId}/shadow-controls`),
  promoteShadow: (cardId: string) => send<Card>('POST', `/cards/${cardId}/shadow-controls/promote`),
  shadowReport: (cardId: string) => request<ShadowReport>(`/cards/${cardId}/shadow-report`),
  versions: (cardId: string) => request<ControlsVersion[]>(`/cards/${cardId}/controls/versions`),
  rollback: (cardId: string, version: number) => send<Card>('POST', `/cards/${cardId}/controls/versions/${version}/rollback`),
  riskAlerts: (companyId?: string) =>
    request<RiskAlert[]>(`/risk/alerts?limit=20${companyId ? `&company_id=${companyId}` : ''}`),
  clearingFile: async () => (await call('/simulator/clearing-file')).text(),
  exampleClearingFile: async () => (await call('/simulator/reconciliation-examples', { method: 'POST' })).text(),
  reconcile: (file: string) =>
    request<ReconciliationRun>('/reconciliation/files', { method: 'POST', body: file, headers: { 'Content-Type': 'text/csv' } }),
  reconciliationRuns: () => request<ReconciliationRun[]>('/reconciliation/runs'),
  reconciliationRun: (id: string) => request<ReconciliationRun>(`/reconciliation/runs/${id}`),
  resolveDiscrepancy: (id: string, note: string, correctBooks: boolean) =>
    send<ReconciliationRun>('POST', `/reconciliation/discrepancies/${id}/resolve`, { note, correct_books: correctBooks }),
  investigator: () => request<{ enabled: boolean; left_today: number }>('/reconciliation/investigator'),
  investigations: (runId: string) => request<Investigation[]>(`/reconciliation/runs/${runId}/investigations`),
  investigate: (id: string) => send<Investigation>('POST', `/reconciliation/discrepancies/${id}/investigate`),
  cardTestingAttack: () => send<AttackResult>('POST', '/simulator/card-testing-attack'),
}

export type LiveMessage =
  | { type: 'swipe'; event: SwipeEvent }
  | { type: 'funding'; event: FundingEvent }
  | { type: 'engine'; event: EngineStatus }
  | { type: 'reconciliation'; event: Reconciliation }
  | { type: 'risk_alert'; event: RiskAlert }

const SWIPE_KINDS: SwipeEvent['kind'][] = [
  'authorization', 'duplicate', 'capture', 'reversal', 'refund', 'expiry', 'stand_in', 'advice',
]

/**
 * Opens the live stream and reconnects if it drops. It reads the stream with fetch, because the
 * browser's own EventSource can't send the sign-in token.
 */
export function subscribe(onMessage: (m: LiveMessage) => void, onConnection: (connected: boolean) => void) {
  const stop = new AbortController()

  function handle(name: string, data: string) {
    const event = JSON.parse(data)
    if (SWIPE_KINDS.some((kind) => kind === name)) onMessage({ type: 'swipe', event })
    else if (name === 'funding' || name === 'engine' || name === 'reconciliation' || name === 'risk_alert') {
      onMessage({ type: name, event })
    }
  }

  async function listen() {
    const res = await call('/events', { signal: stop.signal, headers: { Accept: 'text/event-stream' } })
    onConnection(true)
    const reader = res.body!.pipeThrough(new TextDecoderStream()).getReader()
    let text = ''
    for (;;) {
      const { value, done } = await reader.read()
      if (done) return
      text += value
      const blocks = text.split('\n\n') // a blank line ends each event
      text = blocks.pop()!
      for (const block of blocks) {
        const lines = block.split('\n')
        const name = lines.find((l) => l.startsWith('event:'))?.slice(6).trim()
        const data = lines.filter((l) => l.startsWith('data:')).map((l) => l.slice(5)).join('\n')
        if (name && data) handle(name, data)
      }
    }
  }

  void (async () => {
    while (!stop.signal.aborted) {
      await listen().catch(() => {})
      if (stop.signal.aborted) return
      onConnection(false)
      await new Promise((resolve) => setTimeout(resolve, 2000))
    }
  })()
  return () => stop.abort()
}
