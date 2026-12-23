import { useCallback, useEffect, useState } from 'react'
import { api, type BreakKind, type SettlementBreak, type SettlementRun } from '../lib/api'
import { clock, money } from '../lib/format'
import { Empty, field, Figure, PEOPLE, primaryButton, quietButton, Status, TabIntro, useAction } from './banking'

const KINDS: Record<BreakKind, { title: string; meaning: string }> = {
  missing_from_file: { title: 'Missing from the network’s file', meaning: 'We recorded it, the network didn’t.' },
  missing_from_ledger: { title: 'Missing from our books', meaning: 'The network says it happened. We have no record.' },
  amount_mismatch: { title: 'Different amounts', meaning: 'Both have it, but the amounts don’t agree.' },
  duplicate_in_file: { title: 'Listed twice', meaning: 'The network would take this money a second time.' },
}

/** The day has no time zone of its own, so format it as is. */
const businessDay = (date: string) =>
  new Date(`${date}T00:00:00Z`).toLocaleDateString('en-US', { month: 'short', day: 'numeric', timeZone: 'UTC' })

export function SettlementTab() {
  const [runs, setRuns] = useState<SettlementRun[]>([])
  const [run, setRun] = useState<SettlementRun | null>(null)
  const action = useAction()

  const loadRuns = useCallback(() => api.settlementRuns().then((r) => (setRuns(r), r)), [])
  useEffect(() => {
    loadRuns()
      .then((r) => (r[0] ? api.settlementRun(r[0].id).then((latest) => setRun((current) => current ?? latest)) : undefined))
      .catch(() => {})
  }, [loadRuns])

  const compare = (file: () => Promise<string>) =>
    action.run(async () => {
      setRun(await api.processSettlementFile(await file()))
      await loadRuns()
    })

  return (
    <>
      <TabIntro title="Check the network’s file against our books">
        Every day the card network sends a file of what it processed, for all companies together, and that is the money
        that really moves. This compares it with our ledger line by line and lists every difference for a person to look
        into.
      </TabIntro>
      <div className="mb-8 flex flex-wrap items-center gap-3">
        <button type="button" disabled={action.busy} onClick={() => compare(() => api.simulateSettlementFile(true))} className={primaryButton}>
          {action.busy ? 'Comparing…' : 'Get today’s file, with mistakes'}
        </button>
        <button type="button" disabled={action.busy} onClick={() => compare(() => api.simulateSettlementFile(false))} className={quietButton}>
          Get a correct file
        </button>
        <label className={`cursor-pointer focus-within:outline-2 focus-within:outline-cobalt ${quietButton}`}>
          Upload a file
          <input
            type="file"
            accept=".csv,text/csv,text/plain"
            className="sr-only"
            onChange={(e) => {
              const file = e.target.files?.[0]
              e.target.value = '' // so the same file can be picked again
              if (file) void compare(() => file.text())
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
                    onClick={() => action.run(async () => setRun(await api.settlementRun(r.id)))}
                    className={`flex w-full justify-between gap-3 px-2 py-2 text-left ${r.id === run.id ? 'bg-paper font-semibold' : 'hover:bg-desk-deep/60'}`}
                  >
                    <span>
                      {businessDay(r.business_date)}, checked {clock(r.created_at)}
                    </span>
                    <Status tone={r.open_breaks > 0 ? 'bad' : 'good'}>{r.open_breaks > 0 ? `${r.open_breaks} open` : 'All clear'}</Status>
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

function Result({ run, onRun }: { run: SettlementRun; onRun: (run: SettlementRun) => void }) {
  const difference = run.file_total_minor - run.our_total_minor
  const breaks = run.breaks ?? []
  return (
    <section aria-labelledby="result-title" aria-live="polite">
      <h3 id="result-title" className="mb-3 text-lg font-semibold">
        {businessDay(run.business_date)}, up to {clock(run.cutoff)}
      </h3>
      <dl className="grid grid-cols-2 gap-x-6 gap-y-4 rounded-lg bg-paper p-5 sm:grid-cols-4">
        <Figure label="Network says we owe" value={money(run.file_total_minor)} />
        <Figure label="Our books say" value={money(run.our_total_minor)} />
        <Figure label="Difference" value={money(difference)} tone={difference === 0 ? 'good' : 'bad'} />
        <Figure label="Lines that match" value={`${run.matched} of ${Math.max(run.file_lines, run.our_lines)}`} />
      </dl>
      {breaks.length === 0 ? (
        <p className="mt-5 font-semibold text-approve">Every line matches to the cent.</p>
      ) : (
        <ul className="mt-5 space-y-3">
          {breaks.map((b) => (
            <BreakItem key={b.id} item={b} onRun={onRun} />
          ))}
        </ul>
      )}
    </section>
  )
}

function BreakItem({ item: b, onRun }: { item: SettlementBreak; onRun: (run: SettlementRun) => void }) {
  const [open, setOpen] = useState(false)
  const [text, setText] = useState('')
  const { busy, run, errorNote } = useAction()
  const resolved = b.resolution !== undefined
  return (
    <li className={`rounded-lg border-l-4 bg-paper p-4 ${resolved ? 'border-approve' : 'border-decline'}`}>
      <div className="flex flex-wrap items-start justify-between gap-x-6 gap-y-2">
        <div className="min-w-0">
          <p className="font-semibold">{KINDS[b.kind].title}</p>
          <p className="text-sm text-ink-soft">{KINDS[b.kind].meaning}</p>
          <p className="mt-1 font-receipt text-xs break-all text-ink-soft">
            {b.line_type} {b.network_id}
          </p>
        </div>
        <dl className="flex gap-6 text-sm">
          <div>
            <dt className="text-ink-soft">Network</dt>
            <dd className="font-semibold tabular-nums">{b.file_minor === undefined ? 'Nothing' : money(b.file_minor)}</dd>
          </div>
          <div>
            <dt className="text-ink-soft">Us</dt>
            <dd className="font-semibold tabular-nums">
              {b.our_minor !== undefined ? money(b.our_minor) : b.kind === 'duplicate_in_file' ? 'Once only' : 'Nothing'}
            </dd>
          </div>
        </dl>
      </div>
      {resolved ? (
        <p className="mt-2 text-sm">
          <span className="font-semibold text-approve">Resolved by {b.resolved_by}:</span> {b.resolution}
        </p>
      ) : open ? (
        <form
          className="mt-3 flex flex-wrap gap-2"
          onSubmit={(e) => {
            e.preventDefault()
            void run(async () => onRun(await api.resolveBreak(b.id, PEOPLE[0], text)))
          }}
        >
          <input
            autoFocus
            required
            maxLength={500}
            aria-label="What happened?"
            placeholder="What happened? e.g. the network will correct it tomorrow"
            value={text}
            onChange={(e) => setText(e.target.value)}
            className={`${field} mt-0! min-w-56 flex-1`}
          />
          <button type="submit" disabled={busy || !text.trim()} className={primaryButton}>
            Save
          </button>
        </form>
      ) : (
        <button type="button" onClick={() => setOpen(true)} className="mt-2 text-sm font-semibold text-cobalt underline">
          Resolve
        </button>
      )}
      {errorNote}
    </li>
  )
}
