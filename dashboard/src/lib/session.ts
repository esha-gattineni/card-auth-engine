import { createContext, useContext } from 'react'

/** Who is signed in. The server decides what they may do; this only decides which buttons to show. */
export interface Session {
  token: string
  expires_at: string
  role: 'issuer_admin' | 'finance_admin'
  name: string
  company_id?: string
}

export interface DemoUser {
  email: string
  name: string
  role: Session['role']
}

const KEY = 'session'
let current: Session | null = read()
let onSignedOut: () => void = () => {}

function read(): Session | null {
  try {
    const saved = JSON.parse(localStorage.getItem(KEY) ?? 'null') as Session | null
    return saved && new Date(saved.expires_at) > new Date() ? saved : null
  } catch {
    return null
  }
}

export const savedSession = () => current
export const token = () => current?.token

export function saveSession(session: Session | null) {
  current = session
  try {
    if (session) localStorage.setItem(KEY, JSON.stringify(session))
    else localStorage.removeItem(KEY)
  } catch {
    // private mode: you'll be asked again after a reload
  }
}

/** The server said this token is no longer good. Ignored if a newer one is already in use. */
export function signedOut(rejected?: string) {
  if (!rejected || rejected !== current?.token) return
  saveSession(null)
  onSignedOut()
}

export function whenSignedOut(callback: () => void) {
  onSignedOut = callback
}

export interface SessionContextValue {
  session: Session
  /** One-click users. Empty when this isn't the demo. */
  demoUsers: DemoUser[]
  switchTo: (email: string) => Promise<void>
  signOut: () => Promise<void>
}

export const SessionContext = createContext<SessionContextValue | null>(null)

export function useSession() {
  const value = useContext(SessionContext)
  if (!value) throw new Error('useSession needs a SignIn around it')
  const demo = value.demoUsers.length > 0
  const bank = value.session.role === 'issuer_admin'
  return { ...value, demo, bank, runsDemo: demo && bank }
}
