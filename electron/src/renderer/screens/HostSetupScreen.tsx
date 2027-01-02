import { useEffect, useRef, useState } from 'react'
import { DEFAULT_SERVER_PORT, MAX_NICKNAME_LENGTH, NAME_RULE } from '@shared/constants'
import { useStore } from '../state/store'
import { filterName } from '../utils/filterName'
import styles from './AuthLayout.module.css'

export function HostSetupScreen() {
  const { state, dispatch } = useStore()
  const [nickname, setNickname] = useState('')
  const [port, setPort] = useState(String(DEFAULT_SERVER_PORT))
  // Not persisted to config (unlike nickname/host/port) — a join password
  // is a credential, not a preference to remember across launches.
  const [password, setPassword] = useState('')
  const [busy, setBusy] = useState(false)
  const [error, setError] = useState<string | null>(null)
  // Set once the server actually binds, so a nickname retry after a
  // UserNameInUse rejection reconnects to the already-running server
  // instead of trying (and failing) to bind it a second time.
  const boundPortRef = useRef<number | null>(null)

  useEffect(() => {
    window.portochat.getConfig().then((config) => {
      if (config.lastNickname) setNickname(filterName(config.lastNickname))
      if (config.lastPort) setPort(String(config.lastPort))
    })
  }, [])

  // Surfaces a nickname-in-use rejection back onto this screen instead of
  // silently stranding the user once past the "connected" state — a TCP
  // connect succeeding doesn't mean the nickname was accepted.
  useEffect(() => {
    if (busy && state.nameError) {
      setError(state.nameError)
      setBusy(false)
    }
  }, [state.nameError, busy])

  async function handleStart(): Promise<void> {
    const trimmedName = nickname.trim()
    const portNumber = Number.parseInt(port, 10)
    if (!trimmedName) {
      setError('Enter a nickname.')
      return
    }
    if (!Number.isInteger(portNumber) || portNumber < 1 || portNumber > 65535) {
      setError('Enter a valid port (1-65535).')
      return
    }

    setBusy(true)
    setError(null)
    try {
      if (boundPortRef.current === null) {
        const result = await window.portochat.hostStart(portNumber, password)
        boundPortRef.current = result.port
        dispatch({ type: 'HOST_INFO', port: result.port, lanAddresses: result.lanAddresses })
      }
      // The host authenticates to its own server with the same password it
      // just set — no separate prompt for yourself.
      await window.portochat.clientConnect('127.0.0.1', boundPortRef.current, password)
      dispatch({ type: 'SET_CONNECTION_INFO', host: '127.0.0.1', port: boundPortRef.current, password })
      await window.portochat.setNickname(trimmedName)
      await window.portochat.setConfig({ lastNickname: trimmedName, lastPort: boundPortRef.current })
    } catch (err) {
      setError(err instanceof Error ? err.message : 'Could not start the server.')
      setBusy(false)
    }
  }

  return (
    <div className={styles.page}>
      <div className={styles.card}>
        <button
          className={styles.backLink}
          onClick={() => dispatch({ type: 'SET_PHASE', phase: 'launch' })}
        >
          ← Back
        </button>
        <h1 className={styles.title}>Host a server</h1>
        <p className={styles.subtitle}>
          Starts a chat server on this machine and connects you to it. Other people on your LAN
          can join using this computer's address and the port below.
        </p>

        <div className={styles.field}>
          <label className={styles.label} htmlFor="nickname">
            Nickname{' '}
            <span style={{ color: 'var(--text-muted)', fontWeight: 400 }}>({NAME_RULE})</span>
          </label>
          <input
            id="nickname"
            className={styles.input}
            value={nickname}
            maxLength={MAX_NICKNAME_LENGTH}
            onChange={(e) => setNickname(filterName(e.target.value))}
            onKeyDown={(e) => e.key === 'Enter' && handleStart()}
            autoFocus
          />
        </div>

        <div className={styles.field}>
          <label className={styles.label} htmlFor="port">
            Port
          </label>
          <input
            id="port"
            className={styles.input}
            value={port}
            disabled={boundPortRef.current !== null}
            onChange={(e) => setPort(e.target.value)}
            onKeyDown={(e) => e.key === 'Enter' && handleStart()}
          />
        </div>

        <div className={styles.field}>
          <label className={styles.label} htmlFor="password">
            Password{' '}
            <span style={{ color: 'var(--text-muted)', fontWeight: 400 }}>(optional)</span>
          </label>
          <input
            id="password"
            type="password"
            className={styles.input}
            value={password}
            disabled={boundPortRef.current !== null}
            placeholder="Leave blank for no password"
            onChange={(e) => setPassword(e.target.value)}
            onKeyDown={(e) => e.key === 'Enter' && handleStart()}
          />
        </div>

        <button className={styles.primaryButton} onClick={handleStart} disabled={busy}>
          {busy ? 'Starting…' : boundPortRef.current !== null ? 'Try this nickname' : 'Start hosting'}
        </button>
        <p className={styles.errorText}>{error}</p>
        <p className={styles.hint}>
          The Java version of Port-O-Chat can join too, but only if there is no password.
        </p>
        <p className={styles.hint}>
          This only works for devices on the same local network. Reaching this server from the
          internet requires port forwarding on your router — Port-O-Chat does not do NAT
          traversal or relaying.
        </p>
      </div>
    </div>
  )
}
