import type { UserDto } from '@shared/protocolTypes'
import { avatarColorForUserId, initials } from '../utils/avatarColor'
import styles from './MemberList.module.css'

export function MemberList({
  members,
  usersWithChangedKeys,
  onOpenKey,
  embedded = false
}: {
  members: UserDto[]
  usersWithChangedKeys: string[]
  onOpenKey: (userName: string) => void
  /** True when rendered inside another dialog that already has its own title (see the mobile/tablet members overlay in ChatScreen) — skips this component's own header line. */
  embedded?: boolean
}) {
  return (
    <aside className={embedded ? undefined : styles.panel}>
      {!embedded && <div className={styles.header}>Members — {members.length}</div>}
      {members.map((member) => (
        <button
          key={member.id}
          className={styles.member}
          onClick={() => onOpenKey(member.name)}
          title="View encryption key"
        >
          <span className={styles.avatar} style={{ background: avatarColorForUserId(member.id) }}>
            {initials(member.name)}
          </span>
          <span className={styles.name}>{member.name}</span>
          {usersWithChangedKeys.includes(member.name) && (
            <span title="This user's encryption key has changed">⚠</span>
          )}
        </button>
      ))}
    </aside>
  )
}
