import { useCallback, useEffect, useState, type FormEvent, type ReactNode } from 'react'
import { field, primaryButton } from './components/tabParts'
import { api, ApiError } from './lib/api'
import { saveSession, savedSession, SessionContext, whenSignedOut, type DemoUser, type Session } from './lib/session'

/**
 * Shows the page once someone is signed in. In the demo a visitor is signed in as the bank's admin
 * straight away; otherwise they get a form.
 */
export default function SignIn({ children }: { children: ReactNode }) {
  const [session, setSession] = useState<Session | null>(null)
  const [demoUsers, setDemoUsers] = useState<DemoUser[] | null>(null)
  const [unreachable, setUnreachable] = useState(false)

  const use = useCallback((next: Session | null) => {
    saveSession(next)
    setSession(next)
  }, [])

  const start = useCallback(async () => {
    try {
      const users = await api.demoUsers()
      const saved = savedSession()
      const next = saved ?? (users[0] ? await api.demoLogin(users[0].email) : null)
      setUnreachable(false)
      setDemoUsers(users)
      use(next)
    } catch {
      setUnreachable(true)
    }
  }, [use])

  useEffect(() => {
    whenSignedOut(() => {
      setSession(null)
      void start()
    })
    void start()
  }, [start])

  useEffect(() => {
    if (!unreachable) return
    const timer = window.setInterval(() => void start(), 3000)
    return () => window.clearInterval(timer)
  }, [unreachable, start])

  if (session && demoUsers) {
    const value = {
      session,
      demoUsers,
      switchTo: async (email: string) => use(await api.demoLogin(email)),
      signOut: async () => {
        await api.logout().catch(() => {})
        use(null)
      },
    }
    // A new person gets a fresh page, so nothing the last one saw stays on screen
    return (
      <SessionContext.Provider value={value} key={session.token}>
        {children}
      </SessionContext.Provider>
    )
  }
  if (unreachable) {
    return (
      <p role="alert" className="m-6 rounded-md bg-paper px-4 py-3 text-sm text-decline">
        Can't reach the API. Start it with <code className="font-receipt">make run</code> and this page reconnects on its
        own.
      </p>
    )
  }
  return demoUsers ? <LoginForm onSession={use} /> : null
}

function LoginForm({ onSession }: { onSession: (session: Session) => void }) {
  const [email, setEmail] = useState('')
  const [password, setPassword] = useState('')
  const [busy, setBusy] = useState(false)
  const [error, setError] = useState<string | null>(null)

  async function submit(e: FormEvent) {
    e.preventDefault()
    setBusy(true)
    setError(null)
    try {
      onSession(await api.login(email, password))
    } catch (err) {
      setError(err instanceof ApiError ? err.message : 'Couldn’t reach the API')
      setBusy(false)
    }
  }

  return (
    <main className="mx-auto mt-[12vh] max-w-sm px-4">
      <h1 className="text-[1.75rem] leading-tight font-extrabold tracking-tight">Card authorization engine</h1>
      <form onSubmit={submit} className="mt-6 space-y-4 rounded-lg bg-paper p-6">
        <label className="block text-sm font-medium">
          Email
          <input type="email" required autoFocus autoComplete="username" value={email} onChange={(e) => setEmail(e.target.value)} className={field} />
        </label>
        <label className="block text-sm font-medium">
          Password
          <input type="password" required autoComplete="current-password" value={password} onChange={(e) => setPassword(e.target.value)} className={field} />
        </label>
        {error && (
          <p role="alert" className="text-sm text-decline">
            {error}
          </p>
        )}
        <button type="submit" disabled={busy} className={`${primaryButton} w-full`}>
          {busy ? 'Signing in…' : 'Sign in'}
        </button>
      </form>
    </main>
  )
}
