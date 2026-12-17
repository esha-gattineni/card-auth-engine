import { useEffect, useState } from 'react'
import { api } from './api'

let cached: Promise<boolean> | null = null

/** Whether the engine has an AI copilot configured. Asked once per page load. */
export function useCopilot(): boolean {
  const [enabled, setEnabled] = useState(false)
  useEffect(() => {
    cached ??= api.copilot().then((s) => s.enabled).catch(() => false)
    let live = true
    cached.then((on) => live && setEnabled(on))
    return () => {
      live = false
    }
  }, [])
  return enabled
}
