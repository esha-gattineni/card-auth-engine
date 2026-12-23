import Dashboard from './Dashboard'
import PayTerminal from './PayTerminal'
import SignIn from './SignIn'

/** Two pages: the dashboard, and the phone terminal at /pay (opened from the QR code). */
export default function App() {
  return <SignIn>{window.location.pathname.startsWith('/pay') ? <PayTerminal /> : <Dashboard />}</SignIn>
}
