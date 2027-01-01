import { bytesToHex } from '@noble/hashes/utils.js'
import { MAX_MESSAGE_TEXT_LENGTH } from '@shared/constants'
import type { EncryptionStatus, EncryptionStatusDto } from '@shared/protocolTypes'
import { portochat } from '@proto/portochat'
import type { KnownKeys, MlsIdentity, MlsMember } from './identity'
import { MlsManager, type MembershipChange } from './mlsManager'

const KEY_PACKAGE_COUNT = 10
const MAX_WAITING_MESSAGES = 100
const MAX_REJOINS = 5

/** What a group is used for: a channel, or a direct conversation with another user. */
export interface Target {
  isChannel: boolean
  /** Name of the channel or id of the user. */
  id: string
}

export interface ReceivedMessage {
  /** Name of the user that signed the message. */
  sender: string
  text: string
  isAction: boolean
  target: Target
}

export interface UserKeys {
  /** The trusted key in hex, null if there is none yet. */
  known: string | null
  /** Another key the user has now, null if there is none. */
  changed: string | null
}

export interface EncryptedChatDeps {
  identity: MlsIdentity
  knownKeys: KnownKeys
  /** Finds a username by user id. */
  getUsername: (userId: string) => string | null
  send: (message: portochat.IPortoChatMessage) => void
  /** Called after anything happened that can change a status or the changed keys. */
  onChange: () => void
}

interface Conversation {
  target: Target
  /** Null while waiting for the server. */
  groupId: Uint8Array | null
  /** The request our unconfirmed commit is for. */
  requestId: string | null
  waiting: portochat.IChatContent[]
  /** True until there is a working group again. */
  blocked: boolean
  /** The group we were in according to the server. */
  failedGroupId: Uint8Array | null
  /** Users we wouldn't add. */
  refused: Set<string>
  /** Since the last sign that the group works. */
  rejoins: number
}

const keyOf = (target: Target): string => `${target.isChannel ? 'channel' : 'user'}:${target.id}`

/**
 * Port of the Java app's EncryptedChat: the client's side of end-to-end
 * encrypted chat, for one username on one connection. It makes the group
 * changes the server asks for, and encrypts and decrypts the chat messages.
 *
 * The server decides who is asked to join which group, so it isn't trusted to
 * say who a message is from or who can read a direct conversation.
 *
 * MLS operations are asynchronous here, but have to happen in the order the
 * server sent the messages. So everything that changes state goes through one
 * queue, which takes the place of the Java version's lock.
 */
export class EncryptedChat {
  private readonly mls: MlsManager
  private queue: Promise<unknown> = Promise.resolve()
  private closed = false

  private readonly joinedChannels = new Set<string>()
  private readonly conversations = new Map<string, Conversation>()
  /** Users whose key was rejected during the current operation. */
  private readonly rejected = new Set<string>()
  /** The last rejected key of each user that has one. */
  private readonly changedKeys = new Map<string, string>()

  constructor(private readonly deps: EncryptedChatDeps) {
    this.mls = new MlsManager(deps.identity, (member) => this.checkMember(member))
  }

  // ---- called for actions of the user --------------------------------------

  /**
   * Makes this client available for groups. Call this once the user list has
   * been requested, so users are known before the first group arrives.
   */
  async start(): Promise<void> {
    await this.enqueue(() => this.uploadKeyPackages(KEY_PACKAGE_COUNT))
  }

  /** Stops everything, including what is still in the queue. */
  close(): void {
    this.closed = true
  }

  /** The channels this client is in, for continuing under a new name. */
  getJoinedChannels(): string[] {
    return [...this.joinedChannels]
  }

  /** Call before asking the server to join a channel. */
  channelJoined(channel: string): void {
    this.joinedChannels.add(channel)
  }

  /** Call before telling the server that the user left a channel. */
  async channelParted(channel: string): Promise<void> {
    this.joinedChannels.delete(channel)
    await this.enqueue(async () => this.endConversation({ isChannel: true, id: channel }))
  }

  /** Call when another user has disconnected or doesn't exist. */
  async userGone(userId: string): Promise<void> {
    await this.enqueue(async () => this.endConversation({ isChannel: false, id: userId }))
  }

  /**
   * Encrypts and sends a message. It waits here if the group isn't ready yet.
   * Resolves to false if the message can't be sent.
   */
  async sendMessage(target: Target, text: string, isAction: boolean): Promise<boolean> {
    const sent = await this.enqueue(async () => {
      const isNew = !this.conversations.has(keyOf(target))
      const conversation = this.getOrCreateConversation(target)
      const content: portochat.IChatContent = { text, isAction }
      let accepted = false
      if (text.length > MAX_MESSAGE_TEXT_LENGTH || conversation.blocked) {
        accepted = false
      } else if (this.isReady(conversation)) {
        accepted = await this.encryptAndSend(conversation, content)
      } else if (conversation.waiting.length < MAX_WAITING_MESSAGES) {
        conversation.waiting.push(content)
        accepted = true
      }
      if (isNew && !target.isChannel) this.send({ openDirectGroup: { userId: target.id } })
      return accepted
    })
    return sent ?? false
  }

  /**
   * Trusts the changed key of a user, and restores the conversations that were
   * blocked because of it. Resolves to false if the key can't be stored.
   *
   * @param key The key that the user of this client has checked
   */
  async acceptKey(username: string, key: string): Promise<boolean> {
    const accepted = await this.enqueue(async () => {
      const stored = this.deps.knownKeys.accept({ username, signatureKey: key })
      if (stored) {
        if (this.changedKeys.get(username) === key) this.changedKeys.delete(username)
        for (const conversation of this.conversations.values()) this.retry(conversation, username)
      }
      return stored
    })
    return accepted ?? false
  }

  // ---- state for the user interface ----------------------------------------

  getStatuses(): EncryptionStatusDto[] {
    const statuses = [...this.conversations.values()].map((conversation) => ({
      destinationId: conversation.target.id,
      isChannel: conversation.target.isChannel,
      status: this.statusOf(conversation)
    }))
    // The server starts the group of a channel without being asked
    for (const channel of this.joinedChannels) {
      if (!this.conversations.has(keyOf({ isChannel: true, id: channel }))) {
        statuses.push({ destinationId: channel, isChannel: true, status: 'waiting' })
      }
    }
    return statuses
  }

  isBlocked(target: Target): boolean {
    return this.conversations.get(keyOf(target))?.blocked ?? false
  }

  /** The names of users with a key that isn't trusted. */
  getUsersWithChangedKeys(): string[] {
    return [...this.changedKeys.keys()].sort()
  }

  getKeys(username: string): UserKeys {
    return username === this.deps.identity.username
      ? { known: this.deps.identity.signatureKey, changed: null }
      : {
          known: this.deps.knownKeys.getKey(username),
          changed: this.changedKeys.get(username) ?? null
        }
  }

  // ---- messages from the server --------------------------------------------

  /** Decrypts a chat message. Resolves to null if that isn't possible. */
  receive(message: portochat.IChatMessage): Promise<ReceivedMessage | null> {
    return this.enqueue(async () => {
      const groupId = message.groupId ?? new Uint8Array()
      // Use our own idea of what the group is for, not what the message says
      const conversation = this.findConversation(groupId)
      if (!conversation) return null
      const decrypted = await this.mls.decrypt(groupId, message.encryptedContent ?? new Uint8Array())
      if (!decrypted) return null
      conversation.rejoins = 0
      const content = portochat.ChatContent.decode(decrypted.content)
      return {
        sender: decrypted.sender.username,
        text: content.text,
        isAction: content.isAction,
        target: conversation.target
      }
    })
  }

  /** Handles the messages the server uses to manage groups. Ignores others. */
  async handle(message: portochat.PortoChatMessage): Promise<void> {
    await this.enqueue(async () => {
      if (message.keyPackageRequest) {
        const count = Math.min(KEY_PACKAGE_COUNT, message.keyPackageRequest.count ?? 0)
        await this.uploadKeyPackages(count)
      } else if (message.createGroup) {
        await this.handleCreateGroup(message.createGroup)
      } else if (message.groupWelcome) {
        await this.handleWelcome(message.groupWelcome)
      } else if (message.membershipRequest) {
        await this.handleMembershipRequest(message.membershipRequest)
      } else if (message.commitResult) {
        await this.handleCommitResult(message.commitResult)
      } else if (message.groupCommit) {
        await this.handleCommit(message.groupCommit)
      }
    })
  }

  private async handleCreateGroup(createGroup: portochat.ICreateGroup): Promise<void> {
    const target = toTarget(createGroup.target)
    const groupId = createGroup.groupId
    if (target && groupId && this.isWanted(target)) {
      const conversation = this.replaceGroup(target)
      if (await this.mls.createGroup(groupId)) {
        conversation.groupId = groupId
        await this.sendWaiting(conversation)
      }
    }
  }

  private async handleWelcome(welcome: portochat.IGroupWelcome): Promise<void> {
    const target = toTarget(welcome.target)
    const groupId = welcome.groupId
    if (!target || !groupId || !this.isWanted(target)) return

    const conversation = this.replaceGroup(target)
    // Our old membership may still be there under the same id
    this.mls.leaveGroup(groupId)
    const joined = await this.mls.joinGroup(welcome.welcome ?? new Uint8Array())
    if (joined && isSameId(joined, groupId)) {
      conversation.groupId = groupId
      if (this.hasOnlyExpectedMembers(conversation)) await this.sendWaiting(conversation)
    } else {
      // The welcome can be for another group than announced
      if (joined) this.mls.leaveGroup(joined)
      this.groupFailed(conversation, groupId)
    }
  }

  private async handleMembershipRequest(request: portochat.IMembershipRequest): Promise<void> {
    const groupId = request.groupId ?? new Uint8Array()
    const conversation = this.findConversation(groupId)
    if (!conversation) return

    // This request replaces an earlier one that wasn't confirmed
    this.mls.commitRejected(groupId)
    conversation.requestId = null

    const epoch = this.mls.getEpoch(groupId)
    let change: MembershipChange | null = null
    if (request.remove) {
      change = await this.mls.removeMember(groupId, request.remove.userName ?? '')
    } else if (request.add && this.isExpectedMember(conversation.target, request.add.userName ?? '')) {
      const { userName, keyPackage } = request.add
      change = await this.mls.addMember(groupId, userName ?? '', keyPackage ?? new Uint8Array())
      if (!change && this.rejected.size > 0) {
        this.rejected.forEach((name) => conversation.refused.add(name))
        if (!conversation.target.isChannel) this.block(conversation)
      }
    } else {
      console.warn('Refusing to add an unexpected user to a direct conversation')
    }
    // Without an answer the server asks somebody else
    if (change) {
      conversation.requestId = String(request.requestId ?? 0)
      this.send({
        groupCommit: {
          groupId,
          requestId: request.requestId,
          epoch,
          commit: change.commit,
          welcome: change.welcome ?? undefined
        }
      })
    }
  }

  private async handleCommitResult(result: portochat.ICommitResult): Promise<void> {
    const groupId = result.groupId ?? new Uint8Array()
    const conversation = this.findConversation(groupId)
    // Ignore the result of a commit that was already dropped
    if (!conversation || conversation.requestId !== String(result.requestId ?? 0)) return

    conversation.requestId = null
    if (!result.accepted) {
      this.mls.commitRejected(groupId)
    } else if (this.mls.commitAccepted(groupId)) {
      conversation.blocked = false
      await this.sendWaiting(conversation)
    } else {
      this.mls.leaveGroup(groupId)
      conversation.groupId = null
      this.groupFailed(conversation, groupId)
    }
  }

  private async handleCommit(commit: portochat.IGroupCommit): Promise<void> {
    const groupId = commit.groupId ?? new Uint8Array()
    const conversation = this.findConversation(groupId)
    if (!conversation) return

    conversation.requestId = null
    if (await this.mls.processCommit(groupId, commit.commit ?? new Uint8Array())) {
      conversation.rejoins = 0
      this.hasOnlyExpectedMembers(conversation)
    } else {
      this.mls.leaveGroup(groupId)
      conversation.groupId = null
      this.groupFailed(conversation, groupId)
    }
  }

  // ---- helpers -------------------------------------------------------------

  /** Runs an operation after the ones before it. Resolves to null if this chat was closed or it failed. */
  private enqueue<T>(operation: () => Promise<T>): Promise<T | null> {
    const result = this.queue.then(async () => {
      let value: T | null = null
      if (!this.closed) {
        this.rejected.clear()
        try {
          value = await operation()
        } catch (err) {
          console.error('Encrypted chat operation failed', err)
        }
        if (!this.closed) this.deps.onChange()
      }
      return value
    })
    this.queue = result
    return result
  }

  private send(message: portochat.IPortoChatMessage): void {
    if (!this.closed) this.deps.send(message)
  }

  /**
   * Asks the server for a working group if the conversation was waiting for a
   * key to be accepted.
   */
  private retry(conversation: Conversation, acceptedName: string): void {
    let groupId: Uint8Array | null = null
    if (conversation.blocked && conversation.failedGroupId) {
      groupId = conversation.failedGroupId
    } else if (
      conversation.groupId &&
      conversation.refused.has(acceptedName) &&
      this.mls.getMembers(conversation.groupId).length === 1
    ) {
      // With nobody else in the group, the server makes a new one right away.
      // Otherwise it tries to add the user again by itself.
      groupId = conversation.groupId
      this.mls.leaveGroup(groupId)
      conversation.groupId = null
    }
    if (groupId) {
      conversation.blocked = false
      conversation.failedGroupId = null
      conversation.requestId = null
      conversation.rejoins = 0
      this.send({ rejoinGroup: { groupId } })
    }
  }

  /** Asks to be added again after a group failed, unless that would fail again. */
  private groupFailed(conversation: Conversation, groupId: Uint8Array): void {
    conversation.failedGroupId = groupId
    if (this.rejected.size > 0) {
      this.block(conversation)
    } else if (conversation.rejoins < MAX_REJOINS) {
      conversation.rejoins++
      this.send({ rejoinGroup: { groupId } })
    } else {
      console.error('Giving up on joining the encrypted group')
      this.block(conversation)
    }
  }

  /**
   * Stops sending until there is a working group again. Drops the waiting
   * messages, so they don't turn up much later.
   */
  private block(conversation: Conversation): void {
    conversation.blocked = true
    conversation.waiting = []
  }

  private async uploadKeyPackages(count: number): Promise<void> {
    const keyPackages: Uint8Array[] = []
    for (let i = 0; i < count; i++) keyPackages.push(await this.mls.createKeyPackage())
    this.send({ keyPackageUpload: { keyPackages } })
  }

  /** Checks the key of a member, and remembers it if it was rejected. */
  private checkMember(member: MlsMember): boolean {
    const trusted = this.deps.knownKeys.isTrusted(member)
    if (trusted) {
      this.changedKeys.delete(member.username)
    } else {
      this.rejected.add(member.username)
      this.changedKeys.set(member.username, member.signatureKey)
    }
    return trusted
  }

  /**
   * A group is ready if messages in it reach somebody. Being alone in a channel
   * is fine, but in a direct conversation the other user is missing.
   */
  private isReady(conversation: Conversation): boolean {
    return (
      conversation.groupId !== null &&
      (conversation.target.isChannel || this.mls.getMembers(conversation.groupId).length > 1)
    )
  }

  private statusOf(conversation: Conversation): EncryptionStatus {
    let status: EncryptionStatus = this.isReady(conversation) ? 'encrypted' : 'waiting'
    if (conversation.blocked) status = 'blocked'
    return status
  }

  private async sendWaiting(conversation: Conversation): Promise<void> {
    if (this.isReady(conversation)) {
      const waiting = conversation.waiting
      conversation.waiting = []
      for (const content of waiting) await this.encryptAndSend(conversation, content)
    }
  }

  private async encryptAndSend(
    conversation: Conversation,
    content: portochat.IChatContent
  ): Promise<boolean> {
    const groupId = conversation.groupId
    const plaintext = portochat.ChatContent.encode(content).finish()
    const encrypted = groupId ? await this.mls.encrypt(groupId, plaintext) : null
    if (encrypted) {
      // The server fills in the sender
      this.send({
        chatMessage: {
          destinationId: conversation.target.id,
          isChannel: conversation.target.isChannel,
          groupId,
          encryptedContent: encrypted
        }
      })
    }
    return encrypted !== null
  }

  /**
   * Makes sure that the server didn't get anybody else into a direct
   * conversation. Leaves the group if it did.
   */
  private hasOnlyExpectedMembers(conversation: Conversation): boolean {
    const groupId = conversation.groupId
    const expected =
      groupId !== null &&
      this.mls
        .getMembers(groupId)
        .every((member) => this.isExpectedMember(conversation.target, member.username))
    if (!expected && groupId) {
      console.error('Leaving a direct conversation with an unexpected member')
      this.mls.leaveGroup(groupId)
      conversation.groupId = null
      this.block(conversation)
    }
    return expected
  }

  /** Anybody may be in a channel, but only the two users in a direct conversation. */
  private isExpectedMember(target: Target, username: string): boolean {
    return (
      target.isChannel ||
      username === this.deps.identity.username ||
      username === this.deps.getUsername(target.id)
    )
  }

  /** False for a group that arrives after the user left the channel. */
  private isWanted(target: Target): boolean {
    return target.isChannel
      ? this.joinedChannels.has(target.id)
      : this.deps.getUsername(target.id) !== null
  }

  private getOrCreateConversation(target: Target): Conversation {
    let conversation = this.conversations.get(keyOf(target))
    if (!conversation) {
      conversation = {
        target,
        groupId: null,
        requestId: null,
        waiting: [],
        blocked: false,
        failedGroupId: null,
        refused: new Set(),
        rejoins: 0
      }
      this.conversations.set(keyOf(target), conversation)
    }
    return conversation
  }

  /** Leaves the current group of a conversation, and gets ready for a new one. Keeps waiting messages. */
  private replaceGroup(target: Target): Conversation {
    const conversation = this.getOrCreateConversation(target)
    if (conversation.groupId) this.mls.leaveGroup(conversation.groupId)
    conversation.groupId = null
    conversation.requestId = null
    conversation.blocked = false
    conversation.failedGroupId = null
    conversation.refused.clear()
    return conversation
  }

  private endConversation(target: Target): void {
    const conversation = this.conversations.get(keyOf(target))
    if (conversation?.groupId) this.mls.leaveGroup(conversation.groupId)
    this.conversations.delete(keyOf(target))
  }

  private findConversation(groupId: Uint8Array): Conversation | undefined {
    return [...this.conversations.values()].find(
      (conversation) => conversation.groupId !== null && isSameId(conversation.groupId, groupId)
    )
  }
}

function toTarget(target: portochat.IGroupTarget | null | undefined): Target | null {
  let result: Target | null = null
  if (target?.channel) result = { isChannel: true, id: target.channel }
  else if (target?.userId) result = { isChannel: false, id: target.userId }
  return result
}

function isSameId(a: Uint8Array, b: Uint8Array): boolean {
  return bytesToHex(a) === bytesToHex(b)
}
