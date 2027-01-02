import { useEffect, useState } from 'react'
import { MAX_NICKNAME_LENGTH, NAME_RULE } from '@shared/constants'
import { useStore } from '../state/store'
import { filterName } from '../utils/filterName'
import styles from './AuthLayout.module.css'

/**
 * The browser build's join flow. Host/port are never shown (a browser tab
 * can only join the server that served its own page — see
 * PORTING-NOTES.md) and are pulled from config, which for the browser
 * build resolves to the page's own origin (web/config.ts).
 *
 * On mount, it silently probes the server with an empty password before
 * showing anything — most servers have none set, so this skips the
 * password prompt entirely for the common case.
 */
export function BrowserJoinScreen() {
  const { state, dispatch } = useStore()
  const [step, setStep] = useState<'connecting' | 'password' | 'nickname'>('connecting')
  const [password, setPassword] = useState('')
  const [nickname, setNickname] = useState('')
  const [busy, setBusy] = useState(false)
  const [error, setError] = useState<string | null>(null)

  useEffect(() => {
    let cancelled = false
    void attemptPassword('', true, () => cancelled)
    return () => {
      cancelled = true
    }
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [])

  async function attemptPassword(
    attempt: string,
    silent: boolean,
    isCancelled: () => boolean = () => false
  ): Promise<void> {
    setBusy(true)
    setError(null)
    const { lastHost, lastPort } = await window.portochat.getConfig()
    const host = lastHost ?? ''
    const port = lastPort ?? 0
    try {
      const { passwordAccepted } = await window.portochat.clientConnect(host, port, attempt)
      if (isCancelled()) return
      if (passwordAccepted) {
        dispatch({ type: 'SET_CONNECTION_INFO', host, port, password: attempt })
        setStep('nickname')
      } else {
        if (!silent) setError('Incorrect password.')
        setStep('password')
      }
    } catch (err) {
      if (isCancelled()) return
      setError(err instanceof Error ? err.message : 'Could not connect.')
      setStep('password')
    }
    setBusy(false)
  }

  // Surfaces a nickname-in-use rejection back onto this screen — a
  // successful WS connect doesn't mean the server accepted the nickname.
  useEffect(() => {
    if (busy && step === 'nickname' && state.nameError) {
      setError(state.nameError)
      setBusy(false)
    }
  }, [state.nameError, busy, step])

  function handlePasswordSubmit(): void {
    void attemptPassword(password, false)
  }

  async function handleNicknameSubmit(): Promise<void> {
    const trimmedName = nickname.trim()
    if (!trimmedName) {
      setError('Enter a nickname.')
      return
    }
    setBusy(true)
    setError(null)
    try {
      await window.portochat.setNickname(trimmedName)
      await window.portochat.setConfig({ lastNickname: trimmedName })
    } catch (err) {
      setError(err instanceof Error ? err.message : 'Could not join.')
      setBusy(false)
    }
    // A rejection (name in use) surfaces reactively via state.nameError,
    // watched below; success advances the whole app to the 'chat' phase
    // (see reducer.ts's NAME_RESULT case), unmounting this screen.
  }

  if (step === 'connecting') {
    return (
      <div className={styles.page}>
        <div className={styles.card}>
          <h1 className={styles.title}>Join this chat</h1>
          <p className={styles.subtitle}>Connecting…</p>
        </div>
      </div>
    )
  }

  return (
    <div className={styles.page}>
      <div className={styles.card}>
        <h1 className={styles.title}>Join this chat</h1>

        {step === 'password' ? (
          <>
            <p className={styles.subtitle}>This server requires a password to join.</p>
            <div className={styles.field}>
              <label className={styles.label} htmlFor="join-password">
                Password
              </label>
              <input
                id="join-password"
                type="password"
                className={styles.input}
                value={password}
                autoFocus
                onChange={(e) => setPassword(e.target.value)}
                onKeyDown={(e) => e.key === 'Enter' && handlePasswordSubmit()}
              />
            </div>
            <button className={styles.primaryButton} onClick={handlePasswordSubmit} disabled={busy}>
              {busy ? 'Connecting…' : 'Continue'}
            </button>
          </>
        ) : (
          <>
            <p className={styles.subtitle}>Pick a nickname to join.</p>
            <div className={styles.field}>
              <label className={styles.label} htmlFor="join-nickname">
                Nickname{' '}
              <span style={{ color: 'var(--text-muted)', fontWeight: 400 }}>({NAME_RULE})</span>
              </label>
              <input
                id="join-nickname"
                className={styles.input}
                value={nickname}
                maxLength={MAX_NICKNAME_LENGTH}
                autoFocus
                onChange={(e) => setNickname(filterName(e.target.value))}
                onKeyDown={(e) => e.key === 'Enter' && handleNicknameSubmit()}
              />
            </div>
            <button className={styles.primaryButton} onClick={handleNicknameSubmit} disabled={busy}>
              {busy ? 'Joining…' : 'Join'}
            </button>
          </>
        )}
        <p className={styles.errorText}>{error}</p>
      </div>
    </div>
  )
}
