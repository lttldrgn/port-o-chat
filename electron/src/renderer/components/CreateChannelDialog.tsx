import { useState } from 'react'
import { MAX_CHANNEL_NAME_LENGTH, NAME_RULE } from '@shared/constants'
import authStyles from '../screens/AuthLayout.module.css'
import { filterName } from '../utils/filterName'
import { Modal } from './Modal'

export function CreateChannelDialog({
  onCreate,
  onClose
}: {
  onCreate: (name: string) => void
  onClose: () => void
}) {
  const [name, setName] = useState('')

  function submit(): void {
    if (!name) return
    onCreate(`#${name}`)
    onClose()
  }

  return (
    <Modal title="Join or create a channel" onClose={onClose}>
      <div className={authStyles.field}>
        <label className={authStyles.label} htmlFor="channel-name">
          Channel name{' '}
          <span style={{ color: 'var(--text-muted)', fontWeight: 400 }}>({NAME_RULE})</span>
        </label>
        <input
          id="channel-name"
          className={authStyles.input}
          value={name}
          maxLength={MAX_CHANNEL_NAME_LENGTH - 1}
          placeholder="general"
          autoFocus
          onChange={(e) => setName(filterName(e.target.value))}
          onKeyDown={(e) => e.key === 'Enter' && submit()}
        />
      </div>
      <div style={{ display: 'flex', gap: 8, marginTop: 20 }}>
        <button className={authStyles.secondaryButton} onClick={onClose}>
          Cancel
        </button>
        <button className={authStyles.primaryButton} onClick={submit}>
          Join / create
        </button>
      </div>
    </Modal>
  )
}
