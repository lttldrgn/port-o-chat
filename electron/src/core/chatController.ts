import { IPC_EVENT } from '@shared/ipc-contract'
import type {
  ChannelDto,
  ChannelJoinPartEvent,
  ChannelTopicChangedEvent,
  ChatMessageDto,
  ConnectionStatusEvent,
  ConnectResult,
  EncryptionStateEvent,
  ErrorEvent,
  IdentityEvent,
  NameResultEvent,
  SendMessageParams,
  UserConnectionStatusEvent,
  UserDto,
  UserKeysDto
} from '@shared/protocolTypes'
import { portochat } from '@proto/portochat'
import { EncryptedChat } from './mls/encryptedChat'
import { KnownKeys, loadOrCreateIdentity, type KeyStorage } from './mls/identity'
import { ChatSession } from './session'
import type { ChatTransport } from './transport'

const ErrorType = portochat.ErrorMessage.ErrorType

export type ChatControllerEmit = (channel: string, payload: unknown) => void

export interface ChatControllerDeps {
  /** Where to keep this user's keys and the trusted keys of others. */
  keyStorage: KeyStorage
  /** A fresh transport per connect() call. */
  createTransport: () => ChatTransport
  /** Fans out to IPC (Electron) or an in-page subscriber map (browser) — see IPC_EVENT for the channel names used. */
  emit: ChatControllerEmit
}

/**
 * All the client logic both platforms share: connecting, the roster, and
 * translating between the protocol and the events for the user interface.
 * Platform-specific concerns (the Electron BrowserWindow, host-mode server,
 * OS badge/link-opening) stay out of this file — see ipc/handlers.ts
 * (Electron) and web/api.ts (browser), which both just wire this up
 * differently.
 */
export class ChatController {
  private session: ChatSession | null = null
  private serverName = ''
  /** Null until the server has accepted a username. */
  private encryptedChat: EncryptedChat | null = null
  private userId: string | null = null
  private username: string | null = null
  /** Users that are connected, by id. */
  private readonly usernames = new Map<string, string>()
  private readonly channelMembers = new Map<string, Set<string>>()
  private lastEncryptionState = ''

  constructor(private readonly deps: ChatControllerDeps) {}

  private send<T>(channel: string, payload: T): void {
    this.deps.emit(channel, payload)
  }

  get myUserId(): string | null {
    return this.userId
  }

  // ---- connection -------------------------------------------------------

  /**
   * Connects and submits the join password (empty string if none) — does NOT
   * register a username. Call setNickname once the password was accepted.
   */
  async connect(host: string, port: number, password: string): Promise<ConnectResult> {
    this.disconnect()
    this.serverName = `${host.toLowerCase()}:${port}`

    const session = new ChatSession(this.deps.createTransport())
    this.session = session
    session.on('stateChange', (state: ConnectionStatusEvent['state'], error?: Error) => {
      // A connection that was already replaced is of no interest
      if (this.session !== session) return
      if (state === 'disconnected') this.reset()
      this.send<ConnectionStatusEvent>(IPC_EVENT.connectionStatus, { state, error: error?.message })
    })
    session.on('message', (message: portochat.PortoChatMessage) => {
      if (this.session === session) this.handleMessage(message)
    })

    const passwordAccepted = await session.connect(host, port, password)
    if (!passwordAccepted && this.session === session) this.disconnect()
    return { passwordAccepted }
  }

  disconnect(): void {
    this.session?.disconnect()
    this.session = null
    this.reset()
  }

  private reset(): void {
    this.encryptedChat?.close()
    this.encryptedChat = null
    this.userId = null
    this.username = null
    this.usernames.clear()
    this.channelMembers.clear()
    this.emitEncryptionState()
  }

  /** The server accepted our first username, or a new one. */
  private handleNameSet(nameSet: portochat.IUserNameSet): void {
    const session = this.session
    const name = nameSet.name ?? ''
    const id = nameSet.id ?? ''
    if (!session || !name || !id) return

    // Members are identified by name, so a new name starts over. The server
    // adds us to our channels again under the new name.
    const channels = this.encryptedChat?.getJoinedChannels() ?? []
    this.encryptedChat?.close()
    this.encryptedChat = null
    this.userId = id
    this.username = name
    this.usernames.set(id, name)
    this.send<IdentityEvent>(IPC_EVENT.identity, { userId: id, nickname: name })

    try {
      this.encryptedChat = new EncryptedChat({
        identity: loadOrCreateIdentity(this.deps.keyStorage, name),
        knownKeys: new KnownKeys(this.deps.keyStorage, name, this.serverName),
        getUsername: (userId) => this.usernames.get(userId) ?? null,
        send: (message) => session.send(message),
        onChange: () => this.emitEncryptionState()
      })
    } catch (err) {
      console.error('Unable to load or store the encryption identity', err)
      this.emitError("Your encryption key can't be loaded or stored, so you can't send or read messages.")
    }
    for (const channel of channels) this.encryptedChat?.channelJoined(channel)

    this.send<NameResultEvent>(IPC_EVENT.nameResult, { success: true, name })
    // Broadcasts only tell us about users that connect after we did. Request
    // the others before start(), so they are known when the first group arrives.
    session.requestUserList()
    void this.encryptedChat?.start()
  }

  private emitEncryptionState(): void {
    const state: EncryptionStateEvent = {
      statuses: this.encryptedChat?.getStatuses() ?? [],
      usersWithChangedKeys: this.encryptedChat?.getUsersWithChangedKeys() ?? []
    }
    const serialized = JSON.stringify(state)
    if (serialized !== this.lastEncryptionState) {
      this.lastEncryptionState = serialized
      this.send<EncryptionStateEvent>(IPC_EVENT.encryptionState, state)
    }
  }

  private emitError(message: string): void {
    this.send<ErrorEvent>(IPC_EVENT.errorGeneric, { message })
  }

  // ---- outgoing actions -------------------------------------------------

  async sendMessage(params: SendMessageParams): Promise<void> {
    const { destinationId, isChannel, text, isAction = false } = params
    const userId = this.userId
    const username = this.username
    if (!userId || !username) return

    // Messages to oneself don't need the server
    const toSelf = !isChannel && destinationId === userId
    const target = { isChannel, id: destinationId }
    const chat = this.encryptedChat
    const sent = toSelf || ((await chat?.sendMessage(target, text, isAction)) ?? false)
    if (sent) {
      // The server never echoes a message back to its own sender
      this.send<ChatMessageDto>(IPC_EVENT.chatMessage, {
        clientMessageId: randomId(),
        senderId: userId,
        senderName: username,
        destinationId,
        isChannel,
        isAction,
        message: text,
        timestamp: Date.now()
      })
    } else if (chat?.isBlocked(target)) {
      this.emitError(
        "Your message wasn't sent, because this conversation can't be encrypted right now. Check if somebody's key has changed."
      )
    } else {
      this.emitError("Your message couldn't be sent.")
    }
  }

  joinChannel(name: string): void {
    this.encryptedChat?.channelJoined(name)
    this.session?.joinChannel(name)
    this.session?.requestChannelUserList(name)
    this.emitEncryptionState()
  }

  partChannel(name: string): void {
    void this.encryptedChat?.channelParted(name)
    this.session?.partChannel(name)
    this.channelMembers.delete(name)
  }

  requestChannelList(): void {
    this.session?.requestChannelList()
  }

  setNickname(name: string): void {
    this.session?.setUsername(name)
  }

  setChannelTopic(channel: string, topic: string): void {
    this.session?.setChannelTopic(channel, topic)
  }

  /** The keys of a user, for comparing them with what that user sees. */
  getUserKeys(username: string): UserKeysDto {
    return this.encryptedChat?.getKeys(username) ?? { known: null, changed: null }
  }

  /**
   * Trusts the changed key of a user.
   *
   * @param key The key as it was shown to the user of this app
   */
  async acceptUserKey(username: string, key: string): Promise<boolean> {
    const accepted = (await this.encryptedChat?.acceptKey(username, key)) ?? false
    if (!accepted) this.emitError("The new key couldn't be saved.")
    return accepted
  }

  // ---- incoming message handling -----------------------------------------

  private handleMessage(message: portochat.PortoChatMessage): void {
    switch (message.ApplicationMessage) {
      case 'channelList':
        this.handleChannelList(message.channelList)
        break
      case 'chatMessage':
        void this.handleChatMessage(message.chatMessage)
        break
      case 'errorMessage':
        this.handleErrorMessage(message.errorMessage)
        break
      case 'notification':
        this.handleNotification(message.notification)
        break
      case 'userList':
        this.handleUserList(message.userList)
        break
      case 'channelTopic':
        this.handleChannelTopic(message.channelTopic)
        break
      case 'keyPackageRequest':
      case 'createGroup':
      case 'groupWelcome':
      case 'membershipRequest':
      case 'commitResult':
      case 'groupCommit':
        void this.encryptedChat?.handle(message)
        break
      default:
        break
    }
  }

  private handleChannelList(channelList: portochat.IChannelList | null | undefined): void {
    const names = channelList?.channels?.values ?? []
    const metaByName = new Map((channelList?.channelMeta ?? []).map((m) => [m.channel, m]))
    this.send<ChannelDto[]>(
      IPC_EVENT.channelList,
      names.map((name) => ({
        name,
        creatorId: metaByName.get(name)?.creatorId ?? '',
        topic: metaByName.get(name)?.topic ?? ''
      }))
    )
  }

  private handleChannelTopic(channelTopic: portochat.IChannelTopic | null | undefined): void {
    if (!channelTopic?.channel) return
    this.send<ChannelTopicChangedEvent>(IPC_EVENT.channelTopicChanged, {
      channel: channelTopic.channel,
      topic: channelTopic.topic ?? ''
    })
  }

  private async handleChatMessage(
    chatMessage: portochat.IChatMessage | null | undefined
  ): Promise<void> {
    const userId = this.userId
    const received = chatMessage ? await this.encryptedChat?.receive(chatMessage) : null
    if (!received || !userId) return

    // The name comes from the signature. The sender id in the message is only
    // what the server says, so find it ourselves.
    const { target, sender } = received
    const senderId = target.isChannel ? this.findUserId(sender) : target.id
    this.send<ChatMessageDto>(IPC_EVENT.chatMessage, {
      clientMessageId: randomId(),
      senderId: senderId ?? `unknown:${sender}`,
      senderName: sender,
      destinationId: target.isChannel ? target.id : userId,
      isChannel: target.isChannel,
      isAction: received.isAction,
      message: received.text,
      timestamp: Date.now()
    })
  }

  private findUserId(username: string): string | undefined {
    return [...this.usernames].find(([, name]) => name === username)?.[0]
  }

  private handleErrorMessage(errorMessage: portochat.IErrorMessage | null | undefined): void {
    const detail = errorMessage?.additionalMessage ?? ''
    switch (errorMessage?.errorType) {
      case ErrorType.UserNameInUse:
        this.send<NameResultEvent>(IPC_EVENT.nameResult, { success: false, name: detail })
        break
      case ErrorType.InvalidUserName:
        this.send<NameResultEvent>(IPC_EVENT.nameResult, {
          success: false,
          name: detail,
          error: 'This nickname is empty or too long.'
        })
        break
      case ErrorType.InvalidChannelName:
        this.emitError('This channel name is empty or too long.')
        break
      case ErrorType.NotAuthorized:
        this.emitError(`Only the creator of "${detail}" can change its topic.`)
        break
      case ErrorType.IncorrectPassword:
        this.emitError('This server needs a password.')
        break
      case ErrorType.IncompatibleVersion:
        this.emitError('The server uses another version of Port-O-Chat.')
        break
      default:
        this.emitError(`Channel "${detail}" does not exist or you are not a member.`)
        break
    }
  }

  private handleNotification(notification: portochat.INotification | null | undefined): void {
    if (notification?.channelJoin) {
      const { channel, userId } = notification.channelJoin
      if (channel && userId) this.updateMembership(channel, userId, true)
    } else if (notification?.channelPart) {
      const { channel, userId } = notification.channelPart
      if (channel && userId) this.updateMembership(channel, userId, false)
    } else if (notification?.channelAdded?.channel) {
      const { channel, creatorId } = notification.channelAdded
      this.send<ChannelDto>(IPC_EVENT.channelAdded, {
        name: channel,
        creatorId: creatorId ?? '',
        topic: ''
      })
    } else if (notification?.channelRemoved?.channel) {
      this.channelMembers.delete(notification.channelRemoved.channel)
      this.send<string>(IPC_EVENT.channelRemoved, notification.channelRemoved.channel)
    } else if (notification?.userConnectionStatus?.user) {
      const { user, connected } = notification.userConnectionStatus
      this.handleConnectionStatus(user!, !!connected)
    } else if (notification?.userDoesNotExist) {
      const missingId = notification.userDoesNotExist.user?.id ?? ''
      const name = this.usernames.get(missingId)
      void this.encryptedChat?.userGone(missingId)
      this.emitError(name ? `${name} is not connected.` : 'This user is not connected.')
    } else if (notification?.userNameSet) {
      this.handleNameSet(notification.userNameSet)
    }
  }

  private updateMembership(
    channel: string,
    userId: string,
    joined: boolean,
    disconnected = false
  ): void {
    const members = this.channelMembers.get(channel) ?? new Set<string>()
    if (joined) members.add(userId)
    else members.delete(userId)
    this.channelMembers.set(channel, members)
    this.send<ChannelJoinPartEvent>(IPC_EVENT.channelJoinPart, {
      channel,
      userId,
      joined,
      disconnected
    })
  }

  private handleConnectionStatus(user: portochat.IUserData, connected: boolean): void {
    const id = user.id ?? ''
    if (!id) return
    if (connected) {
      this.usernames.set(id, user.name ?? '')
    } else {
      // The server doesn't send a ChannelPart for a lost connection
      for (const [channel, members] of this.channelMembers) {
        if (members.has(id)) this.updateMembership(channel, id, false, true)
      }
      this.usernames.delete(id)
      void this.encryptedChat?.userGone(id)
    }
    this.send<UserConnectionStatusEvent>(IPC_EVENT.userConnectionStatus, {
      user: { id, name: user.name ?? '' },
      connected
    })
  }

  private handleUserList(userList: portochat.IUserList | null | undefined): void {
    if (!userList) return
    const users: UserDto[] = (userList.users ?? []).map((u) => ({ id: u.id ?? '', name: u.name ?? '' }))
    for (const user of users) this.usernames.set(user.id, user.name)
    if (userList.channel) {
      this.channelMembers.set(userList.channel, new Set(users.map((user) => user.id)))
    }
    this.send<[UserDto[], string | undefined]>(IPC_EVENT.userList, [
      users,
      userList.channel || undefined
    ])
  }
}

/** Not crypto.randomUUID(), which browsers only have in a secure context. */
function randomId(): string {
  const bytes = crypto.getRandomValues(new Uint8Array(16))
  return Array.from(bytes, (byte) => byte.toString(16).padStart(2, '0')).join('')
}
