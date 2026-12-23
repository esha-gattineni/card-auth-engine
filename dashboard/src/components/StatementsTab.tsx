import { useEffect, useState } from 'react'
import { api, type CompanySummary, type Statement } from '../lib/api'
import { mccLabel, money } from '../lib/format'
import { Empty, field, Figure, quietButton, TabIntro } from './banking'

/** Statements run on UTC months, so their dates are shown in UTC too. */
const utcDay = (iso: string) => new Date(iso).toLocaleDateString('en-US', { month: 'short', day: 'numeric', timeZone: 'UTC' })
const monthName = (month: string) =>
  new Date(`${month}-01T00:00:00Z`).toLocaleDateString('en-US', { month: 'long', year: 'numeric', timeZone: 'UTC' })

/** Every month from the first with activity to this one, newest first. */
function monthsSince(first: string) {
  const months: string[] = []
  const now = new Date()
  let y = now.getUTCFullYear()
  let m = now.getUTCMonth() + 1
  for (let i = 0; i < 120; i++) {
    const month = `${y}-${String(m).padStart(2, '0')}`
    months.push(month)
    if (month <= first) break
    if (--m === 0) {
      m = 12
      y--
    }
  }
  return months
}

export function StatementsTab({ company, version }: { company: CompanySummary; version: number }) {
  const [month, setMonth] = useState<string | undefined>(undefined)
  const [statement, setStatement] = useState<Statement | null>(null)
  const [error, setError] = useState<string | null>(null)

  useEffect(() => {
    let current = true // a slow answer for the previous month must not replace this one
    api
      .statement(company.id, month)
      .then((s) => {
        if (!current) return
        setStatement(s)
        setError(null)
      })
      .catch((e: Error) => current && setError(e.message))
    return () => {
      current = false
    }
  }, [company.id, month, version])

  const s = statement
  return (
    <>
      <TabIntro title="Monthly statement">
        Every cent that came in or went out, with a running balance. It’s worked out from the ledger each time you open it,
        so it can’t disagree with the books.
      </TabIntro>
      {error && (
        <p role="alert" className="mb-4 text-sm text-decline">
          {error}
        </p>
      )}
      {s && (
        <>
          <div className="mb-5 flex flex-wrap items-end gap-3">
            <label className="text-sm font-medium">
              Month
              <select value={s.month} onChange={(e) => setMonth(e.target.value)} className={`${field} min-w-44`}>
                {monthsSince(s.first_month).map((m) => (
                  <option key={m} value={m}>
                    {monthName(m)}
                  </option>
                ))}
              </select>
            </label>
            <a href={api.statementCsvUrl(company.id, s.month)} download className={`${quietButton} py-2!`}>
              Download as a spreadsheet (CSV)
            </a>
          </div>
          <dl className="grid grid-cols-2 gap-x-6 gap-y-4 rounded-lg bg-paper p-5 sm:grid-cols-4">
            <Figure label="Started with" value={money(s.opening_minor)} />
            <Figure label="Money in" value={money(s.money_in_minor)} />
            <Figure label="Money out" value={money(s.money_out_minor)} />
            <Figure label={s.month === monthsSince(s.month)[0] ? 'Balance now' : 'Ended with'} value={money(s.closing_minor)} />
          </dl>
          <p className={`mt-3 text-sm font-semibold ${s.matches_ledger ? 'text-approve' : 'text-decline'}`}>
            {s.matches_ledger ? 'Adds up, and matches the ledger to the cent.' : 'This statement does not match the ledger.'}
          </p>
          <div className="mt-8 grid grid-cols-[minmax(0,1fr)] gap-10 lg:grid-cols-[minmax(0,1fr)_minmax(240px,320px)]">
            <section aria-labelledby="lines-title">
              <h3 id="lines-title" className="mb-3 text-lg font-semibold">
                Activity
              </h3>
              {s.lines.length === 0 ? <Empty>Nothing happened this month.</Empty> : <Lines statement={s} />}
            </section>
            <CardSpend spend={s.card_spend} />
          </div>
        </>
      )}
    </>
  )
}

function Lines({ statement: s }: { statement: Statement }) {
  return (
    <div className="overflow-x-auto rounded-lg bg-paper">
      <table className="w-full text-sm">
        <thead>
          <tr className="border-b border-rule text-left text-ink-soft">
            <th className="px-4 py-2 font-medium">Date</th>
            <th className="px-2 py-2 font-medium">What</th>
            <th className="px-2 py-2 text-right font-medium">Amount</th>
            <th className="hidden px-4 py-2 text-right font-medium sm:table-cell">Balance</th>
          </tr>
        </thead>
        <tbody className="divide-y divide-rule/60">
          {s.lines.map((line, i) => (
            // Newest first, so count from the end: a line keeps its key when newer ones arrive
            <tr key={s.lines_total - i}>
              <td className="px-4 py-2 whitespace-nowrap text-ink-soft">{utcDay(line.at)}</td>
              <td className="px-2 py-2">
                {line.description}
                {line.detail && <span className="block text-ink-soft">{line.detail}</span>}
              </td>
              <td className={`px-2 py-2 text-right font-semibold whitespace-nowrap tabular-nums ${line.amount_minor > 0 ? 'text-approve' : ''}`}>
                {line.amount_minor > 0 && '+'}
                {money(line.amount_minor)}
              </td>
              <td className="hidden px-4 py-2 text-right whitespace-nowrap tabular-nums sm:table-cell">{money(line.balance_minor)}</td>
            </tr>
          ))}
        </tbody>
      </table>
      {s.lines_total > s.lines.length && (
        <p className="border-t border-rule px-4 py-3 text-sm text-ink-soft">
          Showing the newest {s.lines.length.toLocaleString()} of {s.lines_total.toLocaleString()} lines. The download has all of them.
        </p>
      )}
    </div>
  )
}

function CardSpend({ spend }: { spend: Statement['card_spend'] }) {
  const most = Math.max(1, ...spend.map((c) => c.amount_minor))
  return (
    <section aria-labelledby="spend-title">
      <h3 id="spend-title" className="mb-3 text-lg font-semibold">
        Card charges by category
      </h3>
      {spend.length === 0 ? (
        <p className="text-sm text-ink-soft">No card charges this month.</p>
      ) : (
        <ul className="space-y-3 text-sm">
          {spend.map((c) => (
            <li key={c.mcc}>
              <div className="flex justify-between gap-3">
                <span>{mccLabel(c.mcc)}</span>
                <span className="font-semibold tabular-nums">{money(c.amount_minor)}</span>
              </div>
              <div className="mt-1 h-2 overflow-hidden rounded-full bg-desk-deep" aria-hidden>
                <div className="h-full rounded-full bg-cobalt" style={{ width: `${(c.amount_minor / most) * 100}%` }} />
              </div>
            </li>
          ))}
        </ul>
      )}
    </section>
  )
}
