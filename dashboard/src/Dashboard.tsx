import { AnimatePresence, motion, useReducedMotion } from 'motion/react'
import { useCallback, useEffect, useRef, useState } from 'react'
import { CardPanel } from './components/CardPanel'
import { MoneyFlow, type MoneyFlowHandle } from './components/MoneyFlow'
import { CatchUpReport, EngineSwitch, OutageBanner } from './components/Outage'
import { ProofPanel, type StressState } from './components/ProofPanel'
import { ReceiptTape } from './components/ReceiptTape'
import {
  api,
  type Card,
  type CompanySummary,
  type EngineStatus,
  type LedgerSummary,
  type LiveMessage,
  type Reconciliation,
  type StressResult,
} from './lib/api'
import { DECLINE_LABELS } from './lib/format'
import { useSession } from './lib/session'
import { playAlarm, playDecision } from './lib/sound'
import { useLiveFeed } from './lib/useLiveFeed'
import { RiskPanel } from './components/RiskPanel'
import { TabBar, TABS, useTab } from './components/TabBar'
import { ReconciliationTab } from './components/ReconciliationTab'

function readSoundSetting() {
  try {
    return localStorage.getItem('sound') === 'on'
  } catch {
    return false
  }
}

interface Toast {
  id: number
  text: string
}

export default function Dashboard() {
  const { bank, demo, runsDemo } = useSession()
  // The network's clearing files cover every company, so that tab is for the bank only
  const tabs = bank ? TABS : TABS.filter((t) => t.id === 'live')
  const [chosenTab, setTab] = useTab()
  const tab = bank ? chosenTab : 'live'
  const [companies, setCompanies] = useState<CompanySummary[]>([])
  const [companyId, setCompanyId] = useState<string | null>(null)
  const [cards, setCards] = useState<Card[]>([])
  const [cardId, setCardId] = useState<string | null>(null)
  const [summary, setSummary] = useState<LedgerSummary | null>(null)
  const [engine, setEngine] = useState<EngineStatus | null>(null)
  const [engineBusy, setEngineBusy] = useState(false)
  const [report, setReport] = useState<Reconciliation | null>(null)
  const [loadError, setLoadError] = useState(false)
  const [sound, setSound] = useState(readSoundSetting)
  const [toasts, setToasts] = useState<Toast[]>([])
  const [help, setHelp] = useState(false)
  const [riskVersion, setRiskVersion] = useState(0)
  const [stress, setStress] = useState<{ running: boolean; result: StressResult | null; error: string | null }>({
    running: false,
    result: null,
    error: null,
  })
  const flow = useRef<MoneyFlowHandle>(null)
  const companyRef = useRef(companyId)
  companyRef.current = companyId
  const soundRef = useRef(sound)
  soundRef.current = sound

  const toast = useCallback((text: string) => {
    const id = Date.now() + Math.random()
    setToasts((t) => [...t.slice(-2), { id, text }])
    window.setTimeout(() => setToasts((t) => t.filter((x) => x.id !== id)), 4500)
  }, [])

  // ---- data loading ---------------------------------------------------

  const loadCompanies = useCallback(async () => {
    try {
      const list = await api.companies()
      setCompanies(list)
      setLoadError(false)
      setCompanyId((current) => current ?? list[0]?.id ?? null)
    } catch {
      setLoadError(true)
    }
  }, [])

  const loadCards = useCallback(async (id: string | null) => {
    if (!id) return
    const list = await api.cards(id).catch(() => null)
    if (!list || companyRef.current !== id) return
    setCards(list)
    setCardId((current) => (current && list.some((c) => c.id === current) ? current : list[0]?.id ?? null))
  }, [])

  const loadSummary = useCallback(() => {
    if (bank) api.ledgerSummary().then(setSummary).catch(() => {})
  }, [bank])

  // Balances change with every event; re-read them at most a few times a second
  const pending = useRef<number | null>(null)
  const refresh = useCallback(() => {
    if (pending.current !== null) return
    pending.current = window.setTimeout(() => {
      pending.current = null
      loadCompanies()
      loadCards(companyRef.current)
      loadSummary()
    }, 300)
  }, [loadCompanies, loadCards, loadSummary])

  // Don't let a waiting refresh run after someone else has signed in
  useEffect(
    () => () => {
      if (pending.current !== null) window.clearTimeout(pending.current)
      pending.current = null
    },
    [],
  )

  const onBatch = useCallback((messages: LiveMessage[]) => {
    flow.current?.push(messages)
    if (messages.some((m) => m.type === 'risk_alert')) setRiskVersion((v) => v + 1)
    if (soundRef.current) {
      const decided = messages.filter(
        (m) => m.type === 'swipe' && (m.event.kind === 'authorization' || m.event.kind === 'stand_in'),
      )
      const last = decided.at(-1)
      if (last && last.type === 'swipe') playDecision(Boolean(last.event.approved))
    }
  }, [])

  const onEngine = useCallback((status: EngineStatus) => {
    setEngine((previous) => {
      if (previous?.online && !status.online && soundRef.current) playAlarm()
      return status
    })
  }, [])

  const { receipts, decisions, totals, connected } = useLiveFeed({
    onBatch,
    onEngine,
    onReconciliation: setReport,
    refresh,
  })

  useEffect(() => {
    loadCompanies()
    loadSummary()
    api.engine().then(setEngine).catch(() => {})
  }, [loadCompanies, loadSummary])

  useEffect(() => {
    setCards([])
    setCardId(null)
    loadCards(companyId)
  }, [companyId, loadCards])

  // ---- actions (buttons and keyboard shortcuts) ------------------------

  const toggleEngine = useCallback(async () => {
    if (!engine || engineBusy) return
    setEngineBusy(true)
    try {
      const next = await api.setEngine(!engine.online)
      setEngine(next)
      if (next.online && next.last_reconciliation) setReport(next.last_reconciliation)
      if (!next.online && soundRef.current) playAlarm()
    } catch (e) {
      toast(e instanceof Error ? e.message : 'Couldn’t change the engine')
    } finally {
      setEngineBusy(false)
      refresh()
    }
  }, [engine, engineBusy, refresh, toast])

  const runStress = useCallback(async () => {
    if (stress.running) return
    setStress((s) => ({ ...s, running: true, error: null }))
    try {
      const result = await api.stress(1000)
      setStress({ running: false, result, error: null })
    } catch (e) {
      setStress((s) => ({ ...s, running: false, error: e instanceof Error ? e.message : 'The stress test failed' }))
    } finally {
      refresh()
    }
  }, [stress.running, refresh])

  const stressState: StressState = { ...stress, run: runStress }

  useEffect(() => {
    function onKey(e: KeyboardEvent) {
      const target = e.target as HTMLElement
      if (e.metaKey || e.ctrlKey || e.altKey || target.closest('input, textarea, select, [contenteditable]')) return
      const key = e.key.toLowerCase()
      if (key === '?') setHelp((h) => !h)
      else if (key === 'escape') setHelp(false)
      else if (/^[1-9]$/.test(key) && tabs[Number(key) - 1]) setTab(tabs[Number(key) - 1].id)
      else if (tab !== 'live') return
      else if (key === 'o' && runsDemo) void toggleEngine()
      else if (key === 't' && runsDemo) void runStress()
      else if ((key === 's' || key === 'd') && cardId && demo) {
        const action = key === 's' ? api.swipe(cardId) : api.doubleSwipe(cardId)
        action
          .then((r) => {
            if ('same_answer' in r) toast(r.same_answer ? 'Same swipe sent twice: one answer, one hold.' : 'Duplicate check failed!')
            else if (r.stand_in) toast(`Engine offline: the network ${r.stand_in.approved ? 'approved' : 'declined'} it.`)
            else if (r.response) toast(r.response.approved ? 'Approved' : `Declined: ${DECLINE_LABELS[r.response.decline_reason!]}`)
          })
          .catch((err: Error) => toast(err.message))
      } else return
      e.preventDefault()
    }
    window.addEventListener('keydown', onKey)
    return () => window.removeEventListener('keydown', onKey)
  }, [cardId, toggleEngine, runStress, toast, tabs, tab, setTab, demo, runsDemo])

  function toggleSound() {
    setSound((on) => {
      try {
        localStorage.setItem('sound', on ? 'off' : 'on')
      } catch {
        // private mode: the setting just won't be remembered
      }
      if (!on) playDecision(true) // a sample, so you know it works
      return !on
    })
  }

  const offline = engine?.online === false

  return (
    <div className="mx-auto max-w-[1520px] px-4 pb-12 sm:px-6 lg:px-8">
      <Header
        connected={connected}
        engine={engine}
        engineBusy={engineBusy}
        onToggleEngine={toggleEngine}
        sound={sound}
        onToggleSound={toggleSound}
        onHelp={() => setHelp(true)}
      />
      <OutageBanner engine={engine} busy={engineBusy} onRecover={runsDemo ? toggleEngine : undefined} />
      {loadError && (
        <p role="alert" className="mb-6 rounded-md bg-paper px-4 py-3 text-sm text-decline">
          Can't reach the API. Start it with <code className="font-receipt">make run</code> and this page reconnects on
          its own.
        </p>
      )}
      <TabBar tabs={tabs} tab={tab} onTab={setTab} />
      <main id="tab-panel" role="tabpanel" aria-labelledby={`tab-${tab}`}>
        {tab === 'reconciliation' ? (
          <ReconciliationTab />
        ) : (
          <div className="grid grid-cols-[minmax(0,1fr)] gap-10 lg:grid-cols-[minmax(300px,350px)_minmax(0,1fr)_minmax(280px,330px)] lg:gap-8">
            <CardPanel
              companies={companies}
              companyId={companyId}
              onCompany={setCompanyId}
              cards={cards}
              cardId={cardId}
              onCard={setCardId}
              refresh={refresh}
            />
            <div className="min-w-0">
              {report && <CatchUpReport report={report} onDismiss={() => setReport(null)} />}
              {bank && <MoneyFlow ref={flow} summary={summary} offline={offline} />}
              <div className={bank ? 'mt-6' : ''}>
                <ReceiptTape receipts={receipts} connected={connected} offline={offline} />
              </div>
            </div>
            <div className="space-y-8">
              <ProofPanel decisions={decisions} totals={totals} stress={stressState} />
              <RiskPanel version={riskVersion} refresh={refresh} />
            </div>
          </div>
        )}
      </main>
      <Toasts toasts={toasts} />
      {help && <ShortcutHelp onClose={() => setHelp(false)} />}
    </div>
  )
}

function Header(props: {
  connected: boolean
  engine: EngineStatus | null
  engineBusy: boolean
  onToggleEngine: () => void
  sound: boolean
  onToggleSound: () => void
  onHelp: () => void
}) {
  const [auto, setAuto] = useState<boolean | null>(null)
  const { runsDemo } = useSession()

  useEffect(() => {
    if (runsDemo) api.autoTraffic().then((r) => setAuto(r.enabled)).catch(() => {})
  }, [runsDemo])

  async function toggleAuto() {
    const r = await api.setAutoTraffic(!auto)
    setAuto(r.enabled)
  }

  return (
    <header className="flex flex-col gap-5 py-6 xl:flex-row xl:items-end xl:justify-between">
      <div>
        <h1 className="text-[1.75rem] leading-tight font-extrabold tracking-tight">Card authorization engine</h1>
        <p className="mt-1 max-w-[62ch] text-ink-soft">
          Swipe a company card and the engine approves or declines it in milliseconds, holds the money, and charges the
          final amount later. Everything below is live.
        </p>
      </div>
      <div className="flex flex-wrap items-center gap-x-5 gap-y-3 text-sm">
        <Account />
        {runsDemo && <EngineSwitch engine={props.engine} busy={props.engineBusy} onToggle={props.onToggleEngine} />}
        {auto !== null && (
          <label className="flex cursor-pointer items-center gap-2">
            <button
              role="switch"
              aria-checked={auto}
              onClick={toggleAuto}
              className={`relative h-6 w-11 rounded-full transition-colors ${auto ? 'bg-cobalt' : 'bg-rule'}`}
            >
              <span
                className={`absolute top-0.5 left-0.5 size-5 rounded-full bg-white shadow transition-transform ${
                  auto ? 'translate-x-5' : ''
                }`}
              />
            </button>
            Background swipes
          </label>
        )}
        <button
          onClick={props.onToggleSound}
          aria-pressed={props.sound}
          className="rounded-md px-2 py-1 hover:bg-desk-deep"
          title="Terminal beeps and printer sound"
        >
          Sound {props.sound ? 'on' : 'off'}
        </button>
        <button onClick={props.onHelp} className="rounded-md px-2 py-1 hover:bg-desk-deep" title="Keyboard shortcuts">
          Shortcuts
        </button>
        <span className="flex items-center gap-2" role="status">
          <span className={`size-2.5 rounded-full ${props.connected ? 'bg-approve' : 'bg-decline'}`} aria-hidden />
          {props.connected ? 'Live' : 'Reconnecting'}
        </span>
      </div>
    </header>
  )
}

/** Who you are. In the demo, a menu to look through someone else's eyes. */
function Account() {
  const { session, demo, demoUsers, switchTo, signOut } = useSession()
  if (!demo) {
    return (
      <span className="flex items-center gap-2">
        {session.name}
        <button onClick={() => void signOut()} className="rounded-md px-2 py-1 font-medium text-cobalt underline">
          Sign out
        </button>
      </span>
    )
  }
  return (
    <label className="flex items-center gap-2">
      Signed in as
      <select
        value={demoUsers.find((u) => u.name === session.name)?.email}
        onChange={(e) => void switchTo(e.target.value).catch(() => {})}
        className="rounded-md border border-rule bg-paper px-2 py-1.5 font-semibold"
      >
        {demoUsers.map((u) => (
          <option key={u.email} value={u.email}>
            {u.name}
          </option>
        ))}
      </select>
    </label>
  )
}

function Toasts({ toasts }: { toasts: Toast[] }) {
  const reduceMotion = useReducedMotion()
  return (
    <div className="pointer-events-none fixed bottom-4 left-4 z-50 flex max-w-sm flex-col gap-2" role="status" aria-live="polite">
      <AnimatePresence>
        {toasts.map((t) => (
          <motion.p
            key={t.id}
            initial={reduceMotion ? false : { opacity: 0, y: 12 }}
            animate={{ opacity: 1, y: 0 }}
            exit={reduceMotion ? undefined : { opacity: 0 }}
            className="rounded-md bg-ink px-4 py-2.5 text-sm text-paper shadow-lg"
          >
            {t.text}
          </motion.p>
        ))}
      </AnimatePresence>
    </div>
  )
}

/** Key, what it does, and who has it: anyone, anyone in the demo, or the demo's bank admin. */
const SHORTCUTS: [string, string, 'all' | 'demo' | 'runsDemo'][] = [
  ['S', 'Swipe the selected card', 'demo'],
  ['D', 'Send the same swipe twice at once', 'demo'],
  ['O', 'Take the engine down, or bring it back', 'runsDemo'],
  ['T', 'Run the 1,000-swipe stress test', 'runsDemo'],
  ['1–2', 'Switch between Live and Reconciliation', 'runsDemo'],
  ['?', 'Show or hide these shortcuts', 'all'],
]

function ShortcutHelp({ onClose }: { onClose: () => void }) {
  const access = useSession()
  return (
    <div className="fixed inset-0 z-50 grid place-items-center bg-ink/40 p-4" onClick={onClose}>
      <div
        role="dialog"
        aria-modal="true"
        aria-labelledby="shortcuts-title"
        className="w-full max-w-sm rounded-lg bg-paper p-6 shadow-2xl"
        onClick={(e) => e.stopPropagation()}
      >
        <h2 id="shortcuts-title" className="text-lg font-semibold">
          Keyboard shortcuts
        </h2>
        <dl className="mt-4 space-y-2 text-sm">
          {SHORTCUTS.filter(([, , who]) => who === 'all' || access[who]).map(([key, what]) => (
            <div key={key} className="flex items-center gap-3">
              <dt>
                <kbd className="inline-grid min-w-7 place-items-center rounded border border-rule bg-white px-1.5 py-0.5 font-receipt text-xs font-semibold shadow-[0_1px_0_var(--color-rule)]">
                  {key}
                </kbd>
              </dt>
              <dd>{what}</dd>
            </div>
          ))}
        </dl>
        <button onClick={onClose} autoFocus className="mt-6 w-full rounded-md bg-ink px-3 py-2 text-sm font-semibold text-paper">
          Close
        </button>
      </div>
    </div>
  )
}
