export interface ChannelRecord {
  readonly name: string
  readonly creatorId: string
  topic: string
  /** User ids currently in the channel. */
  readonly members: Set<string>
}

export interface EnsureChannelResult {
  record: ChannelRecord
  created: boolean
}

export type DepartureResult = 'channel-removed' | 'user-left' | 'not-a-member'

/**
 * In-memory registry of channels. Mirrors the Java ChannelDatabase: created
 * implicitly by the first join, torn down when the last member leaves,
 * channel names are opaque strings (the "#" prefix is a client-only
 * convention, same as the original app). Also tracks `creatorId` (the only user ever authorized to set `topic`) and
 * `topic` itself, neither of which existed in the Java version.
 */
export class ChannelRegistry {
  private channels = new Map<string, ChannelRecord>()

  channelExists(name: string): boolean {
    return this.channels.has(name)
  }

  get(name: string): ChannelRecord | undefined {
    return this.channels.get(name)
  }

  /**
   * Creates the channel if it doesn't exist yet. If it already exists,
   * `creatorId` is ignored — a channel's creator can never change after
   * creation. If the channel is later torn down (last member leaves) and
   * recreated under the same name, it gets a fresh creator and topic.
   */
  ensureChannel(name: string, creatorId: string): EnsureChannelResult {
    const existing = this.channels.get(name)
    if (existing) return { record: existing, created: false }

    const record: ChannelRecord = {
      name,
      creatorId,
      topic: '',
      members: new Set()
    }
    this.channels.set(name, record)
    return { record, created: true }
  }

  isUserInChannel(name: string, userId: string): boolean {
    return this.channels.get(name)?.members.has(userId) ?? false
  }

  addUserToChannel(name: string, userId: string): void {
    this.channels.get(name)?.members.add(userId)
  }

  removeUserFromChannel(name: string, userId: string): DepartureResult {
    const record = this.channels.get(name)
    if (!record || !record.members.has(userId)) return 'not-a-member'

    record.members.delete(userId)
    if (record.members.size === 0) {
      this.channels.delete(name)
      return 'channel-removed'
    }
    return 'user-left'
  }

  /**
   * Removes the user from every channel they're in. Returns the channels that
   * were torn down because of it.
   */
  removeUserFromAllChannels(userId: string): string[] {
    return this.userChannels(userId).filter(
      (name) => this.removeUserFromChannel(name, userId) === 'channel-removed'
    )
  }

  userChannels(userId: string): string[] {
    const result: string[] = []
    for (const record of this.channels.values()) {
      if (record.members.has(userId)) result.push(record.name)
    }
    return result
  }

  getUsersInChannel(name: string): string[] | undefined {
    const record = this.channels.get(name)
    return record ? [...record.members] : undefined
  }

  listChannels(): ChannelRecord[] {
    return [...this.channels.values()]
  }

  /** Returns false if the channel doesn't exist. Caller (router.ts) is responsible for the creator-only authorization check. */
  setTopic(name: string, topic: string): boolean {
    const record = this.channels.get(name)
    if (!record) return false
    record.topic = topic
    return true
  }
}
