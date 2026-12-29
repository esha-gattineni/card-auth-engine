import { useCallback, useEffect, useState } from 'react'
import { api, type Discrepancy, type DiscrepancyKind, type Investigation, type ReconciliationRun } from '../lib/api'
import { clock, money } from '../lib/format'
import { useSession } from '../lib/session'
import { InvestigationPanel } from './InvestigationPanel'
import { Empty, field, Figure, primaryButton, quietButton, Status, TabIntro, useAction } from './tabParts'

const MAX_FILE_BYTES = 2 * 1024 * 1024 // the same as app.limits.clearing-file in application.yml

const KINDS: Record<DiscrepancyKind, string> = {
  missing_clearing: 'Missing clearing',
  unmatched_presentment: 'Unmatched presentment',
  duplicate_presentment: 'Duplicate presentment',
  amount_mismatch: 'Amount mismatch',
  reversal_clearing_conflict: 'Reversal/clearing conflict',
}

/** What "correct our books" would do, in the words of the button's hint. */
const CORRECTIONS: Partial<Record<DiscrepancyKind, string>> = {
  missing_clearing: 'gives the money back to the company',
  amount_mismatch: 'charges the company what the network charged',
  reversal_clearing_conflict: 'charges the company after all',
}

/** The day has no time zone of its own, so format it as is. */
const businessDay = (date: string) =>
  new Date(`${date}T00:00:00Z`).toLocaleDateString('en-US', { month: 'short', day: 'numeric', timeZone: 'UTC' })

export function ReconciliationTab() {
  const [runs, setRuns] = useState<ReconciliationRun[]>([])
  const [run, setRun] = useState<ReconciliationRun | null>(null)
  const action = useAction()
  const { demo } = useSession()

  const loadRuns = useCallback(() => api.reconciliationRuns().then((r) => (setRuns(r), r)), [])
  useEffect(() => {
    loadRuns()
      .then((r) => (r[0] ? api.reconciliationRun(r[0].id).then((latest) => setRun((current) => current ?? latest)) : undefined))
      .catch(() => {})
  }, [loadRuns])

  // Checked here too: a server that stops reading halfway looks like a lost connection to the browser
  const readFile = async (file: File) => {
    if (file.size > MAX_FILE_BYTES) throw new Error('This file is too large. The limit is 2 MB')
    return file.text()
  }

  const compare = (file: () => Promise<string>) =>
    action.run(async () => {
      setRun(await api.reconcile(await file()))
      await loadRuns()
    })

  return (
    <>
      <TabIntro title="Compare the network’s clearing file with our books">
        Clearing is the card network telling us the final amount of each payment. This checks every record against what
        we approved and what we charged, and explains each difference. It never changes the books by itself: a person
        decides, and every decision is kept.
      </TabIntro>
      <div className="mb-8 flex flex-wrap items-center gap-3">
        {demo && (
          <>
            <button type="button" disabled={action.busy} onClick={() => compare(api.exampleClearingFile)} className={primaryButton}>
              {action.busy ? 'Comparing…' : 'Try five new examples'}
            </button>
            <button type="button" disabled={action.busy} onClick={() => compare(api.clearingFile)} className={quietButton}>
              Compare today’s file
            </button>
          </>
        )}
        <label className={`cursor-pointer focus-within:outline-2 focus-within:outline-cobalt ${quietButton}`}>
          Upload a file
          <input
            type="file"
            accept=".csv,text/csv,text/plain"
            className="sr-only"
            onChange={(e) => {
              const file = e.target.files?.[0]
              e.target.value = '' // so the same file can be picked again
              if (file) void compare(() => readFile(file))
            }}
          />
        </label>
      </div>
      {action.errorNote && <div className="-mt-4 mb-6">{action.errorNote}</div>}
      {!run ? (
        <Empty>No files compared yet.</Empty>
      ) : (
        <div className="grid grid-cols-[minmax(0,1fr)] gap-10 lg:grid-cols-[minmax(0,1fr)_minmax(240px,300px)]">
          <Result run={run} onRun={(r) => (setRun(r), void loadRuns().catch(() => {}))} />
          <section aria-labelledby="runs-title">
            <h3 id="runs-title" className="mb-3 text-lg font-semibold">
              Earlier files
            </h3>
            <ul className="divide-y divide-rule border-y border-rule text-sm">
              {runs.map((r) => (
                <li key={r.id}>
                  <button
                    type="button"
                    aria-pressed={r.id === run.id}
                    onClick={() => action.run(async () => setRun(await api.reconciliationRun(r.id)))}
                    className={`flex w-full justify-between gap-3 px-2 py-2 text-left ${r.id === run.id ? 'bg-paper font-semibold' : 'hover:bg-desk-deep/60'}`}
                  >
                    <span>
                      {businessDay(r.business_date)}, checked {clock(r.created_at)}
                    </span>
                    <Status tone={r.open_discrepancies > 0 ? 'bad' : 'good'}>{r.open_discrepancies > 0 ? `${r.open_discrepancies} open` : 'All clear'}</Status>
                  </button>
                </li>
              ))}
            </ul>
          </section>
        </div>
      )}
    </>
  )
}

function Result({ run, onRun }: { run: ReconciliationRun; onRun: (run: ReconciliationRun) => void }) {
  const discrepancies = run.discrepancies ?? []
  const [aiEnabled, setAiEnabled] = useState(false)
  const [answers, setAnswers] = useState<Record<string, Investigation>>({})
  useEffect(() => {
    api.investigator().then((ai) => setAiEnabled(ai.enabled)).catch(() => {}) // off, or an older server
  }, [])
  useEffect(() => {
    api
      .investigations(run.id)
      .then((saved) => setAnswers((now) => ({ ...now, ...Object.fromEntries(saved.map((a) => [a.discrepancy_id, a])) })))
      .catch(() => {})
  }, [run.id])
  return (
    <section aria-labelledby="result-title" aria-live="polite">
      <h3 id="result-title" className="mb-3 text-lg font-semibold">
        {businessDay(run.business_date)}, up to {clock(run.cutoff)}
      </h3>
      <dl className="grid grid-cols-2 gap-x-6 gap-y-4 rounded-lg bg-paper p-5 sm:grid-cols-4">
        <Figure label="Records in the file" value={String(run.presentments)} />
        <Figure label="Network charged" value={money(run.presented_minor)} />
        <Figure label="Records that agree" value={`${run.matched} of ${run.presentments}`} />
        <Figure label="Still open" value={String(run.open_discrepancies)} tone={run.open_discrepancies === 0 ? 'good' : 'bad'} />
      </dl>
      {discrepancies.length === 0 ? (
        <p className="mt-5 font-semibold text-approve">Everything agrees to the cent.</p>
      ) : (
        <ul className="mt-5 space-y-3">
          {discrepancies.map((d) => (
            <DiscrepancyItem
              key={d.id}
              item={d}
              onRun={onRun}
              answer={answers[d.id]}
              onInvestigate={
                aiEnabled ? async () => {
                  const answer = await api.investigate(d.id)
                  setAnswers((now) => ({ ...now, [d.id]: answer }))
                } : undefined
              }
            />
          ))}
        </ul>
      )}
    </section>
  )
}

function DiscrepancyItem({
  item: d,
  onRun,
  answer,
  onInvestigate,
}: {
  item: Discrepancy
  onRun: (run: ReconciliationRun) => void
  answer?: Investigation
  /** Missing when the AI investigator isn't set up */
  onInvestigate?: () => Promise<void>
}) {
  const [open, setOpen] = useState(false)
  const [note, setNote] = useState('')
  const [correct, setCorrect] = useState(false)
  const { busy, run, errorNote } = useAction()
  const ai = useAction()
  const resolved = d.resolved_at !== undefined
  return (
    <li className={`rounded-lg border-l-4 bg-paper p-4 ${resolved ? 'border-approve' : 'border-decline'}`}>
      <div className="flex flex-col items-start justify-between gap-x-6 gap-y-2 sm:flex-row">
        <div className="min-w-0 max-w-[60ch]">
          <p className="font-semibold">
            {KINDS[d.kind]}
            {d.merchant_name && <span className="font-normal"> at {d.merchant_name}</span>}
          </p>
          <p className="text-sm">{d.explanation}</p>
          <p className="mt-1 font-receipt text-xs break-all text-ink-soft">{d.clearing_id ?? d.network_auth_id}</p>
        </div>
        <dl className="grid shrink-0 grid-cols-3 gap-4 text-sm sm:w-64">
          <Amount label="Approved" cents={d.approved_minor} />
          <Amount label="Network" cents={d.presented_minor} />
          <Amount label="Our books" cents={d.booked_minor} />
        </dl>
      </div>
      {answer && <InvestigationPanel answer={answer} />}
      {resolved ? (
        <p className="mt-2 text-sm">
          <span className="font-semibold text-approve">Resolved by {d.resolved_by}:</span> {d.resolution_note}
          <span className="block text-ink-soft">{booksNote(d)}</span>
        </p>
      ) : open ? (
        <form
          className="mt-3 space-y-2"
          onSubmit={(e) => {
            e.preventDefault()
            void run(async () => onRun(await api.resolveDiscrepancy(d.id, note, correct)))
          }}
        >
          <div className="flex flex-wrap gap-2">
            <input
              autoFocus
              required
              maxLength={500}
              aria-label="What did you find out?"
              placeholder="What did you find out?"
              value={note}
              onChange={(e) => setNote(e.target.value)}
              className={`${field} mt-0! min-w-56 flex-1`}
            />
            <button type="submit" disabled={busy || !note.trim()} className={primaryButton}>
              Save
            </button>
          </div>
          {d.can_correct_books ? (
            <label className="flex items-start gap-2 text-sm">
              <input type="checkbox" checked={correct} onChange={(e) => setCorrect(e.target.checked)} className="mt-1" />
              <span>Also correct our books. This adds a new ledger entry that {CORRECTIONS[d.kind]}.</span>
            </label>
          ) : (
            <p className="text-sm text-ink-soft">Our books don’t need a correction here, only a note.</p>
          )}
        </form>
      ) : (
        <div className="mt-2 flex flex-wrap items-center gap-4">
          <button type="button" onClick={() => setOpen(true)} className="text-sm font-semibold text-cobalt underline">
            Resolve
          </button>
          {onInvestigate && !answer && (
            <button type="button" disabled={ai.busy} onClick={() => ai.run(onInvestigate)} className={quietButton}>
              {ai.busy ? 'Investigating…' : 'Ask AI to investigate'}
            </button>
          )}
        </div>
      )}
      {errorNote}
      {ai.errorNote}
    </li>
  )
}

function Amount({ label, cents }: { label: string; cents?: number }) {
  return (
    <div>
      <dt className="text-ink-soft">{label}</dt>
      <dd className="font-semibold tabular-nums">{cents ? money(cents) : 'Nothing'}</dd>
    </div>
  )
}

function booksNote(d: Discrepancy) {
  switch (d.books_action) {
    case 'hold_released':
      return 'New ledger entry: the held money went back to the company.'
    case 'charge_recorded':
      return `New ledger entry: charged ${money(d.presented_minor ?? 0)}.`
    case 'charge_corrected': {
      const cents = d.correction_minor ?? 0
      return `New ledger entry: ${cents > 0 ? `charged ${money(cents)}` : `gave back ${money(-cents)}`}.`
    }
    default:
      return 'The books were not changed.'
  }
}
