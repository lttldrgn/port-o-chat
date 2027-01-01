import type { EncryptionStatus } from '@shared/protocolTypes'
import styles from './EncryptionBadge.module.css'

const LABELS: Record<EncryptionStatus, string> = {
  waiting: '⏳ Setting up encryption…',
  encrypted: '🔒 Encrypted',
  blocked: "⚠ Can't send"
}

const TITLES: Record<EncryptionStatus, string> = {
  waiting: 'Messages are sent once the encryption is ready',
  encrypted: 'Only the members of this conversation can read its messages',
  blocked: "This conversation can't be encrypted right now, so no messages can be sent"
}

const CLASS: Record<EncryptionStatus, string> = {
  waiting: styles.pending!,
  encrypted: styles.encrypted!,
  blocked: styles.warning!
}

/** @param status Undefined for a direct conversation that has no messages yet */
export function EncryptionBadge({ status }: { status: EncryptionStatus | undefined }) {
  return status ? (
    <span className={`${styles.badge} ${CLASS[status]}`} title={TITLES[status]}>
      {LABELS[status]}
    </span>
  ) : null
}
