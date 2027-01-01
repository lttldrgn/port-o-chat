/** Shown in conversations with users that now have another key than the trusted one. */
export function KeyChangeWarningBanner({
  userNames,
  onViewKey
}: {
  userNames: string[]
  onViewKey: (userName: string) => void
}) {
  return (
    <>
      {userNames.map((userName) => (
        <div
          key={userName}
          style={{
            background: 'rgba(240, 178, 50, 0.12)',
            borderBottom: '1px solid var(--warning)',
            color: 'var(--warning)',
            fontSize: 12,
            padding: '8px 20px',
            display: 'flex',
            alignItems: 'center',
            gap: 10
          }}
        >
          <span>
            ⚠ {userName} has another encryption key than before. You can't exchange messages with
            them until you accept it.
          </span>
          <button
            onClick={() => onViewKey(userName)}
            style={{
              background: 'none',
              border: '1px solid var(--warning)',
              color: 'var(--warning)',
              borderRadius: 4,
              padding: '2px 8px',
              fontSize: 11,
              marginLeft: 'auto',
              flexShrink: 0
            }}
          >
            Check key
          </button>
        </div>
      ))}
    </>
  )
}
