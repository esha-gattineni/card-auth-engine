import { useCallback, useRef, useState, type ReactNode } from 'react'

/** Small pieces used by the Reconciliation tab. */

/** The demo has no logins, so every resolution is signed by this name. */
export const DEMO_PERSON = 'Maya Chen'

export const primaryButton =
  'rounded-md bg-cobalt px-4 py-2 text-sm font-semibold text-white hover:bg-cobalt-deep disabled:opacity-60'
export const quietButton =
  'rounded-md border border-ink/25 px-3 py-1.5 text-sm font-medium hover:bg-desk disabled:opacity-60'
export const field = 'mt-1 w-full rounded-md border border-rule bg-white px-3 py-2 text-sm'

export function TabIntro({ title, children }: { title: string; children: ReactNode }) {
  return (
    <div className="mb-6">
      <h2 className="text-xl font-bold tracking-tight">{title}</h2>
      <p className="mt-1 max-w-[70ch] text-ink-soft">{children}</p>
    </div>
  )
}

type Tone = 'good' | 'bad' | 'waiting' | 'plain'

const TONES: Record<Tone, string> = {
  good: 'text-approve',
  bad: 'text-decline',
  waiting: 'text-held',
  plain: 'text-ink-soft',
}

export function Status({ tone, children }: { tone: Tone; children: ReactNode }) {
  return <span className={`shrink-0 text-sm font-semibold ${TONES[tone]}`}>{children}</span>
}

export function Figure({ label, value, tone }: { label: string; value: string; tone?: Tone }) {
  return (
    <div>
      <dt className="text-sm text-ink-soft">{label}</dt>
      <dd className={`text-2xl font-bold tracking-tight tabular-nums ${tone ? TONES[tone] : ''}`}>{value}</dd>
    </div>
  )
}

export function Empty({ children }: { children: ReactNode }) {
  return <p className="rounded-md border border-dashed border-rule px-4 py-8 text-center text-sm text-ink-soft">{children}</p>
}

/** Runs a button's action: one at a time, and shows the server's message if it fails. */
export function useAction() {
  const [busy, setBusy] = useState(false)
  const [error, setError] = useState<string | null>(null)
  const running = useRef(false)
  const run = useCallback(async (action: () => Promise<void>) => {
    if (running.current) return
    running.current = true
    setBusy(true)
    setError(null)
    try {
      await action()
    } catch (e) {
      setError(e instanceof Error ? e.message : 'That didn’t work')
    } finally {
      running.current = false
      setBusy(false)
    }
  }, [])
  const errorNote = error && (
    <p role="alert" className="mt-2 text-sm text-decline">
      {error}
    </p>
  )
  return { busy, run, errorNote }
}
