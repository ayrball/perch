import { createContext, useContext, useEffect, useState, type ReactNode } from 'react'
import { checkoutTestPlan, accountEvents, configured, managePlan, publicMode, returnUrl, startAccount, type Session } from '../lib/account'
import { stopWaiting } from '../lib/tunnel'

const Account = createContext<{ id: string; plan?: string; checkout?: boolean; manage?: boolean; logout: () => void } | null>(null)
export const useAccount = () => useContext(Account)

export function SignOut() {
  const account = useAccount()
  const [state, setState] = useState<'ready' | 'busy' | 'error'>('ready')
  return account && <div>
    <p>Plan · {account.plan}</p>
    {account.checkout && <button className="button" disabled={state === 'busy'} onClick={() => {
      setState('busy')
      checkoutTestPlan().catch(() => setState('error'))
    }}>Try Plus in test checkout</button>}
    {account.manage && <button className="button" disabled={state === 'busy'} onClick={() => {
      setState('busy')
      managePlan().catch(() => setState('error'))
    }}>Manage or cancel plan</button>}
    {state === 'error' && <p role="alert">The plan page is unavailable. Try again later.</p>}
    <button className="button" onClick={account.logout}>Sign out</button>
  </div>
}

export function AccountGate({ children }: { children: ReactNode }) {
  if (!publicMode()) return children
  if (!configured()) return <main className="first-run" role="alert">Hosted sign-in needs HTTPS and complete Auth0 settings.</main>
  return <Hosted>{children}</Hosted>
}

function Hosted({ children }: { children: ReactNode }) {
  const [session, setSession] = useState<Session>()
  const [busy, setBusy] = useState(true)
  const [error, setError] = useState(false)
  const [limited, setLimited] = useState(false)
  useEffect(() => {
    let active = true
    let timer: ReturnType<typeof setTimeout>
    const expire = () => {
      stopWaiting()
      setSession(old => old && { client: old.client, failed: true })
    }
    const limit = () => {
      setLimited(true)
      clearTimeout(timer)
      timer = setTimeout(() => setLimited(false), 60000)
    }
    accountEvents.addEventListener('expired', expire)
    accountEvents.addEventListener('limited', limit)
    startAccount().then(value => {
      if (active) setSession(value)
    }).catch(() => {
      if (active) setError(true)
    }).finally(() => {
      if (active) setBusy(false)
    })
    return () => {
      active = false
      clearTimeout(timer)
      accountEvents.removeEventListener('expired', expire)
      accountEvents.removeEventListener('limited', limit)
    }
  }, [])

  const redirect = async (logout: boolean) => {
    if (!session) return
    setBusy(true)
    stopWaiting()
    try {
      if (logout) await session.client.logout({ logoutParams: { returnTo: returnUrl() } })
      else await session.client.loginWithRedirect()
    } catch {
      setSession({ client: session.client, failed: true })
      setBusy(false)
    }
  }

  if (busy) return <main className="first-run" role="status">Checking account…</main>
  if (session?.accountId) return (
    <Account.Provider value={{ id: session.accountId, plan: session.plan, checkout: session.checkout, manage: session.manage, logout: () => void redirect(true) }}>
      {limited && <p className="notice" role="status">Ticket limit reached. Perch will wait at least one minute before retrying.</p>}
      {children}
    </Account.Provider>
  )
  return (
    <main className="first-run">
      <h1>Perch</h1>
      <p>Sign in with the same account you use on the camera phone.</p>
      {(error || session?.failed) && <p role="alert">Perch could not verify your account. Try again.</p>}
      {session ? <button className="button primary" onClick={() => redirect(false)}>Sign in</button>
        : <button className="button primary" onClick={() => location.reload()}>Reload</button>}
      {session?.failed && <button className="button" onClick={() => redirect(true)}>Sign out</button>}
    </main>
  )
}
