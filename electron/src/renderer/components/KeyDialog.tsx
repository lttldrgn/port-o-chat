import { useEffect, useState } from 'react'
import type { UserKeysDto } from '@shared/protocolTypes'
import authStyles from '../screens/AuthLayout.module.css'
import { useStore } from '../state/store'
import { formatKey } from '../utils/formatKey'
import { Modal } from './Modal'

function KeyText({ label, value }: { label?: string; value: string }) {
  return (
    <>
      {label && <div style={{ fontSize: 12, marginBottom: 4 }}>{label}</div>}
      <div
        style={{
          fontFamily: 'ui-monospace, monospace',
          fontSize: 12,
          background: 'var(--bg-input)',
          border: '1px solid var(--border)',
          borderRadius: 6,
          padding: '14px 8px',
          marginBottom: 12,
          textAlign: 'center',
          whiteSpace: 'pre-wrap'
        }}
      >
        {value}
      </div>
    </>
  )
}

/** Shows the key of a user, and lets the user of this app accept a changed one. */
export function KeyDialog({
  userName,
  isSelf,
  onClose
}: {
  userName: string
  isSelf: boolean
  onClose: () => void
}) {
  const { state } = useStore()
  const [keys, setKeys] = useState<UserKeysDto | null>(null)

  // Also reload when a key changes while this is open
  useEffect(() => {
    let current = true
    window.portochat.getUserKeys(userName).then((loaded) => {
      if (current) setKeys(loaded)
    })
    return () => {
      current = false
    }
  }, [userName, state.usersWithChangedKeys, state.encryptionStatuses])

  const changed = keys?.changed ?? null

  return (
    <Modal title={isSelf ? 'Your encryption key' : `${userName}'s encryption key`} onClose={onClose}>
      <p style={{ fontSize: 12, color: 'var(--text-secondary)', lineHeight: 1.5, marginTop: 0 }}>
        {isSelf
          ? 'Others see this key for you. Compare it with them in person or in a call to be sure that nobody is in between.'
          : `Compare this with the key that ${userName} sees as their own, in person or in a call. If they match, nobody is in between.`}
      </p>
      <KeyText
        label={changed ? 'The key you trust' : undefined}
        value={
          keys?.known
            ? formatKey(keys.known)
            : 'Not known yet. It appears after you share a channel or a direct conversation.'
        }
      />
      {changed && (
        <>
          <KeyText label="The key this user has now" value={formatKey(changed)} />
          <p style={{ fontSize: 12, color: 'var(--warning)' }}>
            ⚠ This can be because {userName} uses another computer or browser, or because somebody
            else uses the name. Only accept the new key after checking it with {userName}.
          </p>
        </>
      )}
      <div style={{ display: 'flex', justifyContent: 'flex-end', gap: 8, marginTop: 20 }}>
        {changed && (
          <button
            className={authStyles.primaryButton}
            style={{ width: 'auto', margin: 0 }}
            onClick={() => {
              window.portochat.acceptUserKey(userName, changed)
              onClose()
            }}
          >
            Accept new key
          </button>
        )}
        <button className={authStyles.secondaryButton} style={{ width: 'auto', margin: 0 }} onClick={onClose}>
          Close
        </button>
      </div>
    </Modal>
  )
}
