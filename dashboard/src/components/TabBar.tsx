import { useCallback, useEffect, useState, type KeyboardEvent } from 'react'

export const TABS = [
  { id: 'live', label: 'Live' },
  { id: 'payments', label: 'Payments' },
  { id: 'disputes', label: 'Disputes' },
  { id: 'settlement', label: 'Settlement' },
  { id: 'statements', label: 'Statements' },
] as const

export type TabId = (typeof TABS)[number]['id']

const fromHash = (): TabId => TABS.find((t) => `#${t.id}` === window.location.hash)?.id ?? 'live'

/** The open tab lives in the address (#payments), so a reload, a shared link and the back button all work. */
export function useTab(): [TabId, (tab: TabId) => void] {
  const [tab, setTab] = useState<TabId>(fromHash)
  useEffect(() => {
    const onHash = () => setTab(fromHash())
    window.addEventListener('hashchange', onHash)
    return () => window.removeEventListener('hashchange', onHash)
  }, [])
  const open = useCallback((next: TabId) => {
    window.location.hash = next
  }, [])
  return [tab, open]
}

export function TabBar({ tab, onTab }: { tab: TabId; onTab: (tab: TabId) => void }) {
  // On a phone the bar scrolls sideways: keep the open tab in view
  useEffect(() => {
    document.getElementById(`tab-${tab}`)?.scrollIntoView({ block: 'nearest', inline: 'nearest' })
  }, [tab])

  function onKeyDown(e: KeyboardEvent) {
    const step = e.key === 'ArrowRight' ? 1 : e.key === 'ArrowLeft' ? -1 : 0
    if (step === 0) return
    e.preventDefault()
    const next = TABS[(TABS.findIndex((t) => t.id === tab) + step + TABS.length) % TABS.length].id
    onTab(next)
    document.getElementById(`tab-${next}`)?.focus()
  }

  return (
    <div role="tablist" aria-label="Sections" onKeyDown={onKeyDown} className="mb-8 flex gap-1 overflow-x-auto border-b border-rule">
      {TABS.map((t) => (
        <button
          key={t.id}
          id={`tab-${t.id}`}
          role="tab"
          aria-selected={t.id === tab}
          aria-controls="tab-panel"
          tabIndex={t.id === tab ? 0 : -1}
          onClick={() => onTab(t.id)}
          className={`-mb-px shrink-0 border-b-[3px] px-4 py-2.5 font-semibold outline-offset-[-2px] transition-colors ${
            t.id === tab ? 'border-cobalt text-ink' : 'border-transparent text-ink-soft hover:text-ink'
          }`}
        >
          {t.label}
        </button>
      ))}
    </div>
  )
}
