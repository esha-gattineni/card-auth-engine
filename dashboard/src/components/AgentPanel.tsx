import { useCallback, useEffect, useState } from 'react'
import { api, type AgentCard, type AgentPurchaseResult } from '../lib/api'
import { DECLINE_LABELS, MCC_LABELS, money } from '../lib/format'
import { useCopilot } from '../lib/useCopilot'

const dollarsToCents = (v: string) => {
  const t = v.trim()
  if (!/^\d+(\.\d{1,2})?$/.test(t)) return undefined
  const cents = Math.round(Number(t) * 100)
  return cents > 0 ? cents : undefined
}

const VERDICT_TEXT: Record<AgentPurchaseResult['intent_verdict'], string> = {
  consistent: 'AI check: fits the mandate',
  inconsistent: 'AI check: does not fit the mandate',
  unclear: 'AI check: unclear, so declined',
  unavailable: 'AI check unavailable, so declined',
  not_required: 'No AI check on this card',
}

/**
 * Cards for AI agents. A person writes the mandate; the agent pays through the engine,
 * which asks the AI copilot whether each purchase fits before swiping the card.
 */
export function AgentPanel({ companyId, refresh }: { companyId: string; refresh: () => void }) {
  const [agents, setAgents] = useState<AgentCard[]>([])
  const [creating, setCreating] = useState(false)
  const copilot = useCopilot()

  const load = useCallback(() => {
    api.agentCards(companyId).then(setAgents).catch(() => setAgents([]))
  }, [companyId])
  useEffect(load, [load])

  return (
    <div className="border-t border-rule pt-6">
      <div className="flex items-baseline justify-between gap-3">
        <h2 className="text-lg font-semibold">AI agent cards</h2>
        <button type="button" onClick={() => setCreating((c) => !c)} className="text-sm font-semibold text-cobalt">
          {creating ? 'Cancel' : 'New agent card'}
        </button>
      </div>
      <p className="mt-1 text-sm text-ink-soft">
        A card an AI agent can spend under your mandate.{' '}
        {copilot ? 'Every purchase is checked by the AI copilot first.' : 'Start the AI copilot to check purchases.'}
      </p>
      {creating && (
        <NewAgentForm
          companyId={companyId}
          onCreated={() => {
            setCreating(false)
            load()
            refresh()
          }}
        />
      )}
      <ul className="mt-4 space-y-4">
        {agents.map((a) => (
          <AgentItem key={a.card.id} agent={a} onPurchase={refresh} />
        ))}
      </ul>
    </div>
  )
}

function NewAgentForm({ companyId, onCreated }: { companyId: string; onCreated: () => void }) {
  const [name, setName] = useState('Design bot')
  const [purpose, setPurpose] = useState('Buy one Figma Professional seat for the design team')
  const [budget, setBudget] = useState('50')
  const [max, setMax] = useState('20')
  const [merchants, setMerchants] = useState('Figma')
  const [singleUse, setSingleUse] = useState(false)
  const [error, setError] = useState<string | null>(null)

  async function create(e: React.FormEvent) {
    e.preventDefault()
    setError(null)
    try {
      await api.createAgentCard({
        company_id: companyId,
        agent_name: name.trim(),
        purpose: purpose.trim(),
        budget_minor: dollarsToCents(budget),
        max_amount_minor: dollarsToCents(max),
        allowed_merchants: merchants.split(',').map((m) => m.trim()).filter(Boolean),
        single_use: singleUse,
        expires_in_hours: 24 * 7,
      })
      onCreated()
    } catch (err) {
      setError(err instanceof Error ? err.message : 'Could not create the card')
    }
  }

  const field = 'mt-1 w-full rounded-md border border-rule bg-white px-2.5 py-1.5'
  return (
    <form onSubmit={create} className="mt-3 space-y-2.5 rounded-lg bg-paper p-4 text-sm">
      <label className="block">
        <span className="text-ink-soft">Agent</span>
        <input value={name} onChange={(e) => setName(e.target.value)} className={field} />
      </label>
      <label className="block">
        <span className="text-ink-soft">Mandate: what it may buy</span>
        <textarea value={purpose} onChange={(e) => setPurpose(e.target.value)} rows={2} className={field} />
      </label>
      <div className="grid grid-cols-2 gap-2.5">
        <label className="block">
          <span className="text-ink-soft">Total budget ($)</span>
          <input value={budget} onChange={(e) => setBudget(e.target.value)} inputMode="decimal" className={field} />
        </label>
        <label className="block">
          <span className="text-ink-soft">Per purchase ($)</span>
          <input value={max} onChange={(e) => setMax(e.target.value)} inputMode="decimal" className={field} />
        </label>
      </div>
      <label className="block">
        <span className="text-ink-soft">Only these merchants (comma-separated, optional)</span>
        <input value={merchants} onChange={(e) => setMerchants(e.target.value)} className={field} />
      </label>
      <label className="flex items-center gap-2">
        <input type="checkbox" checked={singleUse} onChange={(e) => setSingleUse(e.target.checked)} />
        <span>Single use</span>
      </label>
      {error && <p role="alert" className="text-decline">{error}</p>}
      <button type="submit" className="rounded-md bg-ink px-3 py-2 font-semibold text-paper">
        Issue agent card (expires in 7 days)
      </button>
    </form>
  )
}

function AgentItem({ agent, onPurchase }: { agent: AgentCard; onPurchase: () => void }) {
  const { card, mandate } = agent
  const [merchant, setMerchant] = useState(mandate.allowed_merchants?.[0] ?? 'Figma')
  const [mcc, setMcc] = useState('5817')
  const [amount, setAmount] = useState('15')
  const [description, setDescription] = useState('Figma Professional, 1 editor seat, monthly')
  const [busy, setBusy] = useState(false)
  const [result, setResult] = useState<AgentPurchaseResult | null>(null)
  const [error, setError] = useState<string | null>(null)

  async function buy(e: React.FormEvent) {
    e.preventDefault()
    const cents = dollarsToCents(amount)
    if (!cents) return setError('Amount must be a dollar amount like 15 or 9.99')
    setBusy(true)
    setError(null)
    try {
      setResult(await api.agentPurchase(card.id, { name: merchant.trim(), mcc }, cents, description.trim()))
      onPurchase()
    } catch (err) {
      setError(err instanceof Error ? err.message : 'The purchase failed')
    } finally {
      setBusy(false)
    }
  }

  const field = 'w-full rounded-md border border-rule bg-white px-2 py-1'
  return (
    <li className="rounded-lg bg-paper p-4 text-sm">
      <p className="font-semibold">
        {mandate.agent_name} <span className="font-normal text-ink-soft">· card ending {card.last4}</span>
      </p>
      <p className="mt-1">{mandate.purpose}</p>
      <p className="mt-1 text-ink-soft">
        {[
          mandate.budget_minor !== undefined && `Budget ${money(mandate.budget_minor)}`,
          card.controls.per_txn_limit_minor !== undefined && `${money(card.controls.per_txn_limit_minor)} per purchase`,
          mandate.allowed_merchants?.length && `only ${mandate.allowed_merchants.join(', ')}`,
          mandate.single_use && 'single use',
        ]
          .filter(Boolean)
          .join(' · ')}
      </p>
      <p className="mt-1 font-receipt text-[11px] text-ink-soft" title="SHA-256 of the mandate, stamped on every purchase">
        mandate {mandate.mandate_hash.slice(0, 16)}…
      </p>

      <form onSubmit={buy} className="mt-3 space-y-2 border-t border-dashed border-rule pt-3">
        <p className="font-semibold">Let the agent buy something</p>
        <div className="grid grid-cols-[1fr_7rem_4.5rem] gap-2">
          <input aria-label="Merchant" value={merchant} onChange={(e) => setMerchant(e.target.value)} className={field} />
          <select aria-label="Category" value={mcc} onChange={(e) => setMcc(e.target.value)} className={field}>
            {Object.entries(MCC_LABELS).map(([code, label]) => (
              <option key={code} value={code}>
                {label}
              </option>
            ))}
          </select>
          <input aria-label="Amount in dollars" value={amount} onChange={(e) => setAmount(e.target.value)} inputMode="decimal" className={field} />
        </div>
        <input
          aria-label="What the agent says it is buying"
          value={description}
          onChange={(e) => setDescription(e.target.value)}
          className={field}
        />
        <div className="flex flex-wrap gap-2">
          <button type="submit" disabled={busy} className="rounded-md bg-ink px-3 py-1.5 font-semibold text-paper disabled:opacity-60">
            {busy ? 'Checking…' : 'Pay'}
          </button>
          <button
            type="button"
            onClick={() => {
              // Right merchant, right price: only the AI check can catch this one
              setMerchant(mandate.allowed_merchants?.[0] ?? 'Figma')
              setMcc('5817')
              setAmount('18')
              setDescription("Gift card for my friend's birthday")
            }}
            className="rounded-md px-2 py-1.5 text-ink-soft hover:bg-desk"
          >
            Try an off-mandate buy
          </button>
        </div>
        {error && <p role="alert" className="text-decline">{error}</p>}
        {result && (
          <div className="rounded-md bg-desk/50 p-2.5">
            <p className={`font-semibold ${result.approved ? 'text-approve' : 'text-decline'}`}>
              {result.approved ? 'Approved' : `Declined: ${DECLINE_LABELS[result.decline_reason!] ?? result.decline_reason}`}
            </p>
            <p className="mt-0.5">
              {VERDICT_TEXT[result.intent_verdict]}
              {result.intent_reason ? `: ${result.intent_reason}` : ''}
            </p>
            {result.model_used && <p className="mt-0.5 text-[11px] text-ink-soft">Checked by {result.model_used}</p>}
          </div>
        )}
      </form>
    </li>
  )
}
