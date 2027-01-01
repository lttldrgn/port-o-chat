import { useEffect, useMemo, useState } from 'react'
import { ChannelTopicBar } from '../components/ChannelTopicBar'
import { Composer } from '../components/Composer'
import { EncryptionBadge } from '../components/EncryptionBadge'
import { HostPasswordDialog } from '../components/HostPasswordDialog'
import { KeyChangeWarningBanner } from '../components/KeyChangeWarningBanner'
import { KeyDialog } from '../components/KeyDialog'
import { MemberList } from '../components/MemberList'
import { MessageList } from '../components/MessageList'
import { Modal } from '../components/Modal'
import { Sidebar } from '../components/Sidebar'
import { VerifyNudgeBanner } from '../components/VerifyNudgeBanner'
import { useMediaQuery } from '../hooks/useMediaQuery'
import { MAX_RECONNECT_ATTEMPTS, useStore } from '../state/store'
import { conversationKey } from '../state/types'
import styles from './ChatScreen.module.css'

export function ChatScreen() {
  const { state, dispatch } = useStore()
  /** Name of the user whose key is shown. */
  const [keyTarget, setKeyTarget] = useState<string | null>(null)
  const [toast, setToast] = useState<string | null>(null)
  const [showHostPassword, setShowHostPassword] = useState(false)
  const [showMembers, setShowMembers] = useState(false)
  // Tablet/phone-landscape: sidebar + chat both fit, but the always-on
  // member-list column doesn't — it moves behind the header's members
  // button instead (see .membersButton below). Phone portrait goes
  // further and stacks the sidebar and the open conversation as separate
  // full-width screens, one at a time, with a back button between them.
  const isCompact = useMediaQuery('(max-width: 900px)')
  const isMobile = useMediaQuery('(max-width: 600px)')
  // Session-only: names of users we've already nudged to compare keys with,
  // so the prompt shows once per DM per session rather than every time the
  // conversation is reopened.
  const [nudgedUsers, setNudgedUsers] = useState<Set<string>>(new Set())

  function openKey(userName: string): void {
    setNudgedUsers((prev) => (prev.has(userName) ? prev : new Set(prev).add(userName)))
    setKeyTarget(userName)
  }

  useEffect(() => {
    if (!state.generalError) return
    setToast(state.generalError)
    dispatch({ type: 'CLEAR_GENERAL_ERROR' })
  }, [state.generalError, dispatch])

  useEffect(() => {
    if (!toast) return
    const timer = setTimeout(() => setToast(null), 5000)
    return () => clearTimeout(timer)
  }, [toast])

  // Don't let the members overlay from a previous conversation flash back
  // up when a new one is opened.
  useEffect(() => {
    setShowMembers(false)
  }, [state.activeConversation])

  useEffect(() => {
    window.portochat.requestChannelList()
  }, [])

  const active = state.activeConversation
  const activeKey = active ? conversationKey(active) : null
  const messages = activeKey ? (state.messages[activeKey] ?? []) : []

  const title = active
    ? active.type === 'channel'
      ? active.name
      : (state.users[active.userId]?.name ?? 'Unknown user')
    : null

  const members = useMemo(() => {
    if (!active) return []
    if (active.type === 'channel') {
      const ids = state.channelMembers[active.name] ?? []
      return ids.map((id) => state.users[id]).filter((u): u is NonNullable<typeof u> => !!u)
    }
    const user = state.users[active.userId]
    return user ? [user] : []
  }, [active, state.channelMembers, state.users])

  const encryptionStatus = activeKey ? state.encryptionStatuses[activeKey] : undefined
  const changedMembers = members
    .map((member) => member.name)
    .filter((name) => state.usersWithChangedKeys.includes(name))

  return (
    <div className={styles.page}>
      {state.connection !== 'connected' && (
        <div className={styles.reconnectBanner}>
          {state.reconnectStatus === 'exhausted' ? (
            <>
              <span>Couldn't reconnect to the server.</span>
              <button
                className={styles.reconnectButton}
                onClick={() => dispatch({ type: 'MANUAL_RECONNECT' })}
              >
                Retry
              </button>
            </>
          ) : (
            <span>
              Disconnected from server — reconnecting
              {state.reconnectAttempt > 0 &&
                ` (attempt ${state.reconnectAttempt}/${MAX_RECONNECT_ATTEMPTS})`}
              …
            </span>
          )}
        </div>
      )}
      {state.hostInfo && (
        <div className={styles.hostBanner}>
          <span className={styles.hostBannerStrong}>Hosting</span>
          <span>on port</span>
          <span className={styles.hostBannerAddr}>{state.hostInfo.port}</span>
          {state.hostInfo.lanAddresses.length > 0 ? (
            <>
              <span>— reachable on your LAN at</span>
              {state.hostInfo.lanAddresses.map((addr) => (
                <span className={styles.hostBannerAddr} key={addr}>
                  {addr}:{state.hostInfo?.port}
                </span>
              ))}
            </>
          ) : (
            <span>— no LAN network interface detected</span>
          )}
          <button
            className={styles.hostSettingsButton}
            title="Change server password"
            aria-label="Change server password"
            onClick={() => setShowHostPassword(true)}
          >
            ⚙️
          </button>
        </div>
      )}

      {showHostPassword && <HostPasswordDialog onClose={() => setShowHostPassword(false)} />}
      <div className={styles.layout}>
        {(!isMobile || !active) && <Sidebar onOpenKey={openKey} />}

        {(!isMobile || !!active) && (
        <div className={styles.mainColumn}>
          {active && title ? (
            <>
              <div className={styles.header}>
                {isMobile && (
                  <button
                    className={styles.backButton}
                    aria-label="Back to conversation list"
                    onClick={() => dispatch({ type: 'DESELECT_CONVERSATION' })}
                  >
                    ←
                  </button>
                )}
                <span className={styles.headerTitle}>
                  {active.type === 'channel' ? title : `@${title}`}
                </span>
                <div className={styles.headerSpacer} />
                <EncryptionBadge status={encryptionStatus} />
                {isCompact && (
                  <button
                    className={styles.membersButton}
                    aria-label="Show members"
                    title="Members"
                    onClick={() => setShowMembers(true)}
                  >
                    👥
                  </button>
                )}
                {active.type === 'channel' && (
                  <button
                    className={styles.leaveButton}
                    onClick={() => {
                      window.portochat.partChannel(active.name)
                      dispatch({ type: 'CLOSE_CONVERSATION', ref: active })
                    }}
                  >
                    Leave
                  </button>
                )}
              </div>
              {active.type === 'channel' && (
                <ChannelTopicBar
                  channel={active.name}
                  topic={state.channels[active.name]?.topic ?? ''}
                  canEdit={
                    !!state.myUserId && state.channels[active.name]?.creatorId === state.myUserId
                  }
                />
              )}
              <KeyChangeWarningBanner userNames={changedMembers} onViewKey={openKey} />
              {active.type === 'dm' &&
                encryptionStatus === 'encrypted' &&
                changedMembers.length === 0 &&
                !nudgedUsers.has(title) && (
                  <VerifyNudgeBanner
                    userName={title}
                    onViewKey={() => openKey(title)}
                    onDismiss={() => setNudgedUsers((prev) => new Set(prev).add(title))}
                  />
                )}
              <MessageList
                messages={messages}
                myUserId={state.myUserId}
                myNickname={state.myNickname}
                firstUnreadMessageId={activeKey ? state.firstUnreadMessageId[activeKey] : undefined}
              />
              <Composer
                key={activeKey}
                target={active}
                placeholder={active.type === 'channel' ? `Message ${title}` : `Message @${title}`}
              />
            </>
          ) : (
            <div className={styles.emptyState}>
              <div>👋 Pick a channel or a direct message to get started.</div>
            </div>
          )}
        </div>
        )}

        {active && !isCompact && (
          <MemberList
            members={members}
            usersWithChangedKeys={state.usersWithChangedKeys}
            onOpenKey={openKey}
          />
        )}
      </div>

      {active && isCompact && showMembers && (
        <Modal title={`Members — ${members.length}`} onClose={() => setShowMembers(false)}>
          <MemberList
            embedded
            members={members}
            usersWithChangedKeys={state.usersWithChangedKeys}
            onOpenKey={(userName) => {
              setShowMembers(false)
              openKey(userName)
            }}
          />
        </Modal>
      )}

      {keyTarget && (
        <KeyDialog
          userName={keyTarget}
          isSelf={keyTarget === state.myNickname}
          onClose={() => setKeyTarget(null)}
        />
      )}

      {toast && (
        <div className={styles.toastStack}>
          <div className={styles.toast}>{toast}</div>
        </div>
      )}
    </div>
  )
}
