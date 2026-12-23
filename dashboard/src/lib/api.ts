// Talks to the Java API. All amounts are integer cents (`*_minor`), JSON is snake_case.
// In development Vite proxies these paths to :8080. In production set VITE_API_URL.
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

export interface BacktestChange {
  authorization_id: string
  at: string
  merchant_name: string
  mcc: string
  amount_minor: number
  was_approved: boolean
  was_decline_reason?: DeclineReason
  now_approved: boolean
  now_decline_reason?: DeclineReason
  detail?: string
}

export interface BacktestReport {
  from: string
  to: string
  swipes: number
  current: { approved: number; approved_minor: number; declined: number }
  draft: { approved: number; approved_minor: number; declined: number }
  newly_declined: number
  newly_declined_minor: number
  newly_approved: number
  newly_approved_minor: number
  draft_declines_by_reason: Partial<Record<DeclineReason, number>>
  changes: BacktestChange[]
  changes_truncated: boolean
  assumptions: string[]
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
  kind: 'card_testing_card' | 'card_testing_merchant'
  card_id?: string
  card_last4?: string
  cardholder_name?: string
  company_id?: string
  merchant_name?: string
  detail: string
  action: 'card_frozen' | 'merchant_blocked'
  created_at: string
}

export interface AttackResult {
  merchant_name: string
  attempts: number
  approved: number
  declined_for_card_testing: number
  cards_frozen: number
}

export interface AgentApproval {
  id: string
  card_id: string
  status: 'pending' | 'approving' | 'approved' | 'declined' | 'expired'
  agent_name: string
  merchant_name: string
  mcc: string
  amount_minor: number
  description: string
  verdict: string
  reason?: string
  decided_by?: string
  authorization_id?: string
  expires_at: string
  created_at: string
  swipe_approved?: boolean
  swipe_decline_reason?: DeclineReason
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
  mandate_hash?: string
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
  payments_in_transit_minor: number
  external_bank_minor: number
  dispute_credits_minor: number
}

/** A supplier paid by bank transfer. */
export interface Payee {
  id: string
  name: string
  routing_number: string
  account_last4: string
}

export type PaymentStatus = 'pending_approval' | 'processing' | 'settled' | 'rejected' | 'returned'

export interface BankPayment {
  id: string
  company_id: string
  payee_id: string
  payee_name: string
  payee_account_last4: string
  amount_minor: number
  memo?: string
  status: PaymentStatus
  needs_approval: boolean
  created_by: string
  decided_by?: string
  return_code?: string
  created_at: string
}

export type DisputeReason = 'fraud' | 'duplicate' | 'not_received' | 'not_as_described' | 'wrong_amount'
export type DisputeStatus = 'waiting_for_merchant' | 'under_review' | 'won' | 'lost'

export interface Dispute {
  id: string
  authorization_id: string
  company_id: string
  merchant_name: string
  card_last4: string
  cardholder_name: string
  amount_minor: number
  reason: DisputeReason
  note?: string
  status: DisputeStatus
  merchant_evidence?: string
  respond_by: string
  resolution?: string
  unrecovered_minor: number
  created_at: string
}

export interface DisputableCharge {
  authorization_id: string
  merchant_name: string
  mcc: string
  card_last4: string
  cardholder_name: string
  charged_minor: number
  disputable_minor: number
  created_at: string
}

export type BreakKind = 'missing_from_file' | 'missing_from_ledger' | 'amount_mismatch' | 'duplicate_in_file'

export interface SettlementBreak {
  id: string
  kind: BreakKind
  line_type: 'charge' | 'refund' | 'chargeback'
  network_id: string
  file_minor?: number
  our_minor?: number
  resolved_by?: string
  resolution?: string
}

/** The network's file for a day, compared with our books. */
export interface SettlementRun {
  id: string
  business_date: string
  cutoff: string
  file_lines: number
  file_total_minor: number
  our_lines: number
  our_total_minor: number
  matched: number
  open_breaks: number
  created_at: string
  breaks?: SettlementBreak[]
}

export interface StatementLine {
  at: string
  kind: string
  description: string
  detail?: string
  amount_minor: number
  balance_minor: number
}

export interface Statement {
  company_name: string
  month: string
  first_month: string
  opening_minor: number
  money_in_minor: number
  money_out_minor: number
  closing_minor: number
  matches_ledger: boolean
  card_spend: { mcc: string; amount_minor: number; charges: number }[]
  lines_total: number
  lines: StatementLine[]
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

/** Which model the copilot's router picked, why, and what the call cost. */
export interface CopilotMeta {
  model_used: 'gpt-4' | 'claude'
  fallback_used?: boolean
  routing: { model_selected: string; complexity_score: number; reason: string }
  usage: { cost_usd?: number; latency_ms: number }
}

export interface RuleDraft extends CopilotMeta {
  controls: CardControls
  summary: string
  unsupported: string[]
  assumptions: string[]
}

export interface Explanation extends CopilotMeta {
  headline: string
  explanation: string
  next_steps: string[]
}

export interface AgentMandate {
  card_id: string
  agent_name: string
  purpose: string
  budget_minor?: number
  allowed_merchants?: string[]
  expires_at?: string
  single_use: boolean
  require_intent_check: boolean
  approval_above_minor?: number
  max_purchases_per_hour?: number
  mandate_hash: string
  created_at: string
}

export interface AgentCard {
  card: Card
  mandate: AgentMandate
  spent_minor: number
  remaining_budget_minor?: number
}

export interface NewAgentCard {
  company_id: string
  agent_name: string
  purpose: string
  budget_minor?: number
  max_amount_minor?: number
  allowed_merchants?: string[]
  allowed_mccs?: string[]
  expires_in_hours?: number
  single_use?: boolean
  require_intent_check?: boolean
  approval_above_minor?: number
  max_purchases_per_hour?: number
}

export type IntentVerdict = 'consistent' | 'inconsistent' | 'unclear' | 'unavailable' | 'not_required'

export interface AgentPurchaseResult {
  approved: boolean
  decline_reason?: DeclineReason
  authorization_id?: string
  available_after_minor?: number
  intent_verdict: IntentVerdict
  intent_reason?: string
  model_used?: string
  mandate_hash: string
  status: 'approved' | 'declined' | 'pending_approval'
  approval_id?: string
}

export class ApiError extends Error {
  constructor(message: string, readonly status: number) {
    super(message)
  }
}

async function call(path: string, init?: RequestInit): Promise<Response> {
  const res = await fetch(API_URL + path, {
    ...init,
    headers: { 'Content-Type': 'application/json', ...(init?.headers ?? {}) },
  })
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
  copilot: () => request<{ enabled: boolean }>('/copilot'),
  draftControls: (cardId: string, text: string) => send<RuleDraft>('POST', `/cards/${cardId}/controls/draft`, { text }),
  explain: (authorizationId: string, audience: 'cardholder' | 'admin' = 'admin') =>
    send<Explanation>('POST', `/authorizations/${authorizationId}/explanation`, { audience }),
  agentCards: (companyId: string) => request<AgentCard[]>(`/companies/${companyId}/agent-cards`),
  createAgentCard: (body: NewAgentCard) => send<AgentCard>('POST', '/agent-cards', body),
  agentPurchase: (cardId: string, merchant: { name: string; mcc: string }, cents: number, description: string) =>
    send<AgentPurchaseResult>('POST', `/agent-cards/${cardId}/purchases`, {
      merchant: { ...merchant, country: 'US' },
      amount_minor: cents,
      description,
    }),
  agentApprovals: (companyId: string, status = 'pending') =>
    request<AgentApproval[]>(`/companies/${companyId}/agent-approvals?status=${status}`),
  approveAgentPurchase: (id: string) => send<AgentPurchaseResult>('POST', `/agent-approvals/${id}/approve`, { by: 'Dashboard admin' }),
  declineAgentPurchase: (id: string) => send<AgentApproval>('POST', `/agent-approvals/${id}/decline`, { by: 'Dashboard admin' }),
  backtest: (cardId: string, controls: CardControls, days = 30) =>
    send<BacktestReport>('POST', `/cards/${cardId}/backtest`, { controls, days }),
  startShadow: (cardId: string, controls: CardControls) => send<Card>('PUT', `/cards/${cardId}/shadow-controls`, controls),
  stopShadow: (cardId: string) => send<Card>('DELETE', `/cards/${cardId}/shadow-controls`),
  promoteShadow: (cardId: string) => send<Card>('POST', `/cards/${cardId}/shadow-controls/promote`),
  shadowReport: (cardId: string) => request<ShadowReport>(`/cards/${cardId}/shadow-report`),
  versions: (cardId: string) => request<ControlsVersion[]>(`/cards/${cardId}/controls/versions`),
  rollback: (cardId: string, version: number) => send<Card>('POST', `/cards/${cardId}/controls/versions/${version}/rollback`),
  riskAlerts: (companyId?: string) =>
    request<RiskAlert[]>(`/risk/alerts?limit=20${companyId ? `&company_id=${companyId}` : ''}`),
  payees: (companyId: string) => request<Payee[]>(`/companies/${companyId}/payees`),
  addPayee: (companyId: string, payee: { name: string; routing_number: string; account_number: string }) =>
    send<Payee>('POST', `/companies/${companyId}/payees`, payee),
  bankPayments: (companyId: string) =>
    request<{ approval_above_minor: number; payments: BankPayment[] }>(`/companies/${companyId}/bank-payments`),
  /** The key stays the same when a failed request is retried, so the supplier is never paid twice. */
  createBankPayment: (
    companyId: string,
    payment: { payee_id: string; amount_minor: number; memo?: string; created_by: string },
    idempotencyKey: string,
  ) => send<BankPayment>('POST', `/companies/${companyId}/bank-payments`, payment, { 'Idempotency-Key': idempotencyKey }),
  decideBankPayment: (id: string, decision: 'approve' | 'reject', by: string) =>
    send<BankPayment>('POST', `/bank-payments/${id}/${decision}`, { by }),
  returnBankPayment: (id: string) => send<BankPayment>('POST', `/network/bank-payments/${id}/returns`, { code: 'R02' }),
  disputes: (companyId: string) => request<Dispute[]>(`/companies/${companyId}/disputes`),
  disputableCharges: (companyId: string) => request<DisputableCharge[]>(`/companies/${companyId}/disputable-charges`),
  openDispute: (authorizationId: string, body: { reason: DisputeReason; amount_minor?: number; note?: string }) =>
    send<Dispute>('POST', `/authorizations/${authorizationId}/disputes`, body),
  merchantAnswers: (disputeId: string, evidence: string) =>
    send<Dispute>('POST', `/network/disputes/${disputeId}/evidence`, { evidence }),
  decideDispute: (disputeId: string, outcome: 'won' | 'lost') =>
    send<Dispute>('POST', `/network/disputes/${disputeId}/decision`, { outcome }),
  simulateSettlementFile: async (withMistakes: boolean) =>
    (await call(`/simulator/settlement-file?with_mistakes=${withMistakes}`)).text(),
  processSettlementFile: (text: string) =>
    request<SettlementRun>('/settlement/files', { method: 'POST', body: text, headers: { 'Content-Type': 'text/csv' } }),
  settlementRuns: () => request<SettlementRun[]>('/settlement/runs'),
  settlementRun: (id: string) => request<SettlementRun>(`/settlement/runs/${id}`),
  resolveBreak: (id: string, by: string, resolution: string) =>
    send<SettlementRun>('POST', `/settlement/breaks/${id}/resolve`, { by, resolution }),
  statement: (companyId: string, month?: string) =>
    request<Statement>(`/companies/${companyId}/statement${month ? `?month=${month}` : ''}`),
  statementCsvUrl: (companyId: string, month: string) => `${API_URL}/companies/${companyId}/statement.csv?month=${month}`,
  cardTestingAttack: () => send<AttackResult>('POST', '/simulator/card-testing-attack'),
}

export type LiveMessage =
  | { type: 'swipe'; event: SwipeEvent }
  | { type: 'funding'; event: FundingEvent }
  | { type: 'engine'; event: EngineStatus }
  | { type: 'reconciliation'; event: Reconciliation }
  | { type: 'risk_alert'; event: RiskAlert }
  | { type: 'agent_approval'; event: AgentApproval }
  | { type: 'bank_payment'; event: BankPayment }
  | { type: 'dispute'; event: Dispute }

const SWIPE_KINDS: SwipeEvent['kind'][] = [
  'authorization', 'duplicate', 'capture', 'reversal', 'refund', 'expiry', 'stand_in', 'advice',
]

/** Opens the live stream. The browser reconnects on its own if the connection drops. */
export function subscribe(onMessage: (m: LiveMessage) => void, onConnection: (connected: boolean) => void) {
  const source = new EventSource(API_URL + '/events')
  source.onopen = () => onConnection(true)
  source.onerror = () => onConnection(false)
  const parse = (msg: Event) => JSON.parse((msg as MessageEvent).data)
  for (const kind of SWIPE_KINDS) {
    source.addEventListener(kind, (msg) => onMessage({ type: 'swipe', event: parse(msg) }))
  }
  source.addEventListener('funding', (msg) => onMessage({ type: 'funding', event: parse(msg) }))
  source.addEventListener('engine', (msg) => onMessage({ type: 'engine', event: parse(msg) }))
  source.addEventListener('reconciliation', (msg) => onMessage({ type: 'reconciliation', event: parse(msg) }))
  source.addEventListener('risk_alert', (msg) => onMessage({ type: 'risk_alert', event: parse(msg) }))
  source.addEventListener('agent_approval', (msg) => onMessage({ type: 'agent_approval', event: parse(msg) }))
  source.addEventListener('bank_payment', (msg) => onMessage({ type: 'bank_payment', event: parse(msg) }))
  source.addEventListener('dispute', (msg) => onMessage({ type: 'dispute', event: parse(msg) }))
  return () => source.close()
}
