import {
  EXTENSIONS_VERSION,
  MAX_CHANNEL_NAME_LENGTH,
  MAX_CHANNEL_TOPIC_LENGTH,
  MAX_NICKNAME_LENGTH,
  PROTOCOL_VERSION
} from '@shared/constants'
import { portochat } from '@proto/portochat'
import type { ChannelRegistry } from './channelRegistry'
import type { GroupManager } from './groupManager'
import type { PeerConnection } from './peer'
import type { UserRecord, UserRegistry } from './userRegistry'

const ErrorType = portochat.ErrorMessage.ErrorType
const RequestType = portochat.Request.RequestType

function userToUserData(user: UserRecord): portochat.IUserData {
  return { id: user.id, name: user.name ?? '' }
}

/**
 * Routes incoming protocol messages and maintains user/channel state.
 * Equivalent to the Java Server.java, plus channel topics and a join password.
 * Transport-agnostic (operates purely on PeerConnection) so it can be
 * exercised in unit tests without a real socket.
 *
 * Chat messages and everything about their encryption go to the GroupManager.
 * Neither can read any of it.
 */
export class ChatRouter {
  /** Null = no password required. Set/changed live via setPassword — see ipc/handlers.ts's hostSetPassword. */
  private password: string | null = null

  constructor(
    private readonly users: UserRegistry,
    private readonly channels: ChannelRegistry,
    private readonly groups: GroupManager
  ) {}

  setPassword(password: string | null): void {
    this.password = password && password.length > 0 ? password : null
  }

  handleConnect(peer: PeerConnection, host: string): UserRecord {
    return this.users.addConnection(peer, host)
  }

  handleDisconnect(peer: PeerConnection): void {
    const user = this.users.removeConnection(peer)
    if (!user) return

    const removedChannels = this.channels.removeUserFromAllChannels(user.id)
    this.groups.userDisconnected(user)
    for (const channel of removedChannels) {
      this.broadcastToAll({ notification: { channelRemoved: { channel } } })
    }
    // Clients take the user out of the remaining channels themselves
    if (user.name !== null) this.broadcastConnectionStatus(userToUserData(user), false)
  }

  handleMessage(peer: PeerConnection, message: portochat.PortoChatMessage): void {
    const user = this.users.getByPeer(peer)
    if (!user || !this.checkVersion(user, message)) return

    if (message.hello) {
      peer.send({ hello: { protocolVersion: PROTOCOL_VERSION, extensions: EXTENSIONS_VERSION } })
    } else if (message.ping) {
      peer.send({ pong: { timestamp: message.ping.timestamp ?? 0 } })
    } else if (message.pong) {
      this.users.touchLastSeen(user)
    } else if (message.response) {
      if (message.response.responseType === portochat.Response.ResponseType.ServerKeyAccepted) {
        peer.enableEncryption()
      }
    } else if (message.request) {
      this.handleRequest(user, message.request)
    } else if (user.name !== null) {
      this.handleUserMessage(user, message)
    }
  }

  /**
   * Makes sure a client's first message is a Hello with our protocol version.
   * Otherwise the client is told and disconnected.
   */
  private checkVersion(user: UserRecord, message: portochat.PortoChatMessage): boolean {
    if (user.versionCheck === 'waiting') {
      // Without a Hello the client is from before there was a version check
      if (message.hello?.protocolVersion === PROTOCOL_VERSION) {
        user.versionCheck = 'accepted'
        user.supportsExtensions = (message.hello.extensions ?? 0) > 0
      } else {
        this.rejectClient(user)
      }
    }
    return user.versionCheck === 'accepted'
  }

  private rejectClient(user: UserRecord): void {
    user.versionCheck = 'rejected'
    user.peer.sendLast({
      errorMessage: {
        errorType: ErrorType.IncompatibleVersion,
        additionalMessage: String(PROTOCOL_VERSION)
      }
    })
  }

  /** Handles messages that only users with a name may send. */
  private handleUserMessage(user: UserRecord, message: portochat.PortoChatMessage): void {
    if (message.chatMessage) {
      this.handleChatMessage(user, message.chatMessage)
    } else if (message.notification?.channelPart) {
      this.handleChannelPart(user, message.notification.channelPart.channel ?? '')
    } else if (message.keyPackageUpload) {
      this.groups.addKeyPackages(user, message.keyPackageUpload.keyPackages ?? [])
    } else if (message.openDirectGroup) {
      this.handleOpenDirectGroup(user, message.openDirectGroup.userId ?? '')
    } else if (message.groupCommit) {
      this.groups.handleCommit(user, message.groupCommit)
    } else if (message.rejoinGroup) {
      this.groups.rejoin(user, message.rejoinGroup.groupId ?? new Uint8Array())
    } else if (message.channelTopic) {
      this.handleSetChannelTopic(user, message.channelTopic)
    }
  }

  // ---- Request handling -------------------------------------------------

  private handleRequest(user: UserRecord, request: portochat.IRequest): void {
    const value = request.stringRequestData?.value ?? ''
    switch (request.requestType) {
      case RequestType.SetUserPublicKey:
        user.peer.offerKey(request.byteData ?? new Uint8Array())
        break
      case RequestType.SetJoinPassword:
        this.handleSetJoinPassword(user, value)
        break
      case RequestType.SetUserName:
        this.handleSetUserName(user, value)
        break
      default:
        if (user.name !== null) this.handleUserRequest(user, request.requestType, value)
        break
    }
  }

  /** Handles requests that only users with a name may make. */
  private handleUserRequest(
    user: UserRecord,
    requestType: portochat.Request.RequestType | null | undefined,
    value: string
  ): void {
    switch (requestType) {
      case RequestType.ChannelList:
        this.sendChannelList(user)
        break
      case RequestType.ChannelUserList:
        this.sendChannelUserList(user, value)
        break
      case RequestType.ChannelJoin:
        this.handleChannelJoin(user, value)
        break
      case RequestType.UserList:
        user.peer.send({ userList: { users: this.users.listNamed().map(userToUserData) } })
        break
      default:
        break
    }
  }

  private sendChannelList(user: UserRecord): void {
    const channels = this.channels.listChannels()
    user.peer.send({
      channelList: {
        channels: { values: channels.map((c) => c.name) },
        channelMeta: channels.map((c) => ({
          channel: c.name,
          creatorId: c.creatorId,
          topic: c.topic
        }))
      }
    })
  }

  private sendChannelUserList(user: UserRecord, channelName: string): void {
    const memberIds = this.channels.getUsersInChannel(channelName)
    if (memberIds) {
      const members = memberIds.map((id) => this.users.getById(id)).filter((u) => u !== undefined)
      user.peer.send({ userList: { users: members.map(userToUserData), channel: channelName } })
    } else {
      this.sendError(user, ErrorType.ChannelDoesNotExist, channelName)
    }
  }

  private handleSetUserName(user: UserRecord, newName: string): void {
    const oldData = userToUserData(user)
    const rename = user.name !== null
    if (!rename && this.password !== null && !user.passwordAccepted) {
      // A Java client can't send a password. It doesn't know our error either
      // and would wait forever, so use the one it can show.
      if (user.supportsExtensions) this.sendError(user, ErrorType.IncorrectPassword)
      else this.rejectClient(user)
    } else if (newName.length === 0 || newName.length > MAX_NICKNAME_LENGTH) {
      this.sendError(user, ErrorType.InvalidUserName)
    } else if (!this.users.setName(user, newName)) {
      this.sendError(user, ErrorType.UserNameInUse, newName)
    } else {
      this.users.touchLastSeen(user)
      if (rename) {
        this.announceRename(user, oldData)
      } else {
        this.broadcastConnectionStatus(userToUserData(user), true)
      }
      user.peer.send({ notification: { userNameSet: { name: newName, id: user.id } } })
    }
  }

  /**
   * Tells the others about a new name as if the user had reconnected. There is
   * no message for it, and the Java client ignores a new name for a user it
   * already knows. It would then refuse to let the user into a conversation.
   */
  private announceRename(user: UserRecord, oldData: portochat.IUserData): void {
    this.broadcastConnectionStatus(oldData, false, user.id)
    this.broadcastConnectionStatus(userToUserData(user), true)
    for (const channel of this.channels.userChannels(user.id)) {
      this.broadcastToChannel(channel, user.id, {
        notification: { channelJoin: { channel, userId: user.id } }
      })
    }
    // After the others know the new name, since this asks them to add it
    this.groups.userRenamed(user)
  }

  /**
   * A password change only ever gates users that don't have a name yet. An
   * already-registered user is never kicked or re-challenged retroactively
   * when the host changes the password while running.
   */
  private handleSetJoinPassword(user: UserRecord, attempt: string): void {
    if (this.password === null || attempt === this.password) {
      user.passwordAccepted = true
      user.peer.send({ notification: { passwordAccepted: {} } })
    } else {
      this.sendError(user, ErrorType.IncorrectPassword)
    }
  }

  private handleChannelJoin(user: UserRecord, channelName: string): void {
    if (channelName.length === 0 || channelName.length > MAX_CHANNEL_NAME_LENGTH) {
      this.sendError(user, ErrorType.InvalidChannelName)
      return
    }

    const { record, created } = this.channels.ensureChannel(channelName, user.id)
    if (created) {
      this.broadcastToAll({
        notification: { channelAdded: { channel: channelName, creatorId: record.creatorId } }
      })
    }
    this.channels.addUserToChannel(channelName, user.id)
    this.broadcastToChannel(channelName, user.id, {
      notification: { channelJoin: { channel: channelName, userId: user.id } }
    })
    this.groups.channelJoined(channelName, user)
  }

  // ---- Messages of named users ------------------------------------------

  /** Only the channel's creator (immutable, set at creation) may change its topic. */
  private handleSetChannelTopic(user: UserRecord, channelTopic: portochat.IChannelTopic): void {
    const channelName = channelTopic.channel ?? ''
    const record = this.channels.get(channelName)
    if (!record) {
      this.sendError(user, ErrorType.ChannelDoesNotExist, channelName)
    } else if (record.creatorId !== user.id) {
      this.sendError(user, ErrorType.NotAuthorized, channelName)
    } else {
      const topic = (channelTopic.topic ?? '').slice(0, MAX_CHANNEL_TOPIC_LENGTH)
      this.channels.setTopic(channelName, topic)
      this.broadcastToAll({ channelTopic: { channel: channelName, topic } })
    }
  }

  private handleChannelPart(user: UserRecord, channelName: string): void {
    const result = this.channels.removeUserFromChannel(channelName, user.id)
    if (result === 'not-a-member') return

    if (result === 'channel-removed') {
      this.broadcastToAll({ notification: { channelRemoved: { channel: channelName } } })
    } else {
      this.broadcastToChannel(channelName, user.id, {
        notification: { channelPart: { channel: channelName, userId: user.id } }
      })
    }
    this.groups.channelParted(channelName, user)
  }

  private handleChatMessage(user: UserRecord, chatMessage: portochat.IChatMessage): void {
    if (this.groups.relayChat(user, chatMessage)) return

    const destination = chatMessage.destinationId ?? ''
    if (chatMessage.isChannel && !this.channels.channelExists(destination)) {
      this.sendError(user, ErrorType.ChannelDoesNotExist, destination)
    } else if (!chatMessage.isChannel && !this.users.getById(destination)) {
      this.sendUserDoesNotExist(user, destination)
    }
  }

  private handleOpenDirectGroup(user: UserRecord, otherId: string): void {
    const other = this.users.getById(otherId)
    if (other && other.name !== null) this.groups.openDirectGroup(user, other)
    else this.sendUserDoesNotExist(user, otherId)
  }

  private sendUserDoesNotExist(user: UserRecord, missingId: string): void {
    user.peer.send({ notification: { userDoesNotExist: { user: { id: missingId } } } })
  }

  private sendError(
    user: UserRecord,
    errorType: portochat.ErrorMessage.ErrorType,
    additionalMessage = ''
  ): void {
    user.peer.send({ errorMessage: { errorType, additionalMessage } })
  }

  private broadcastConnectionStatus(
    user: portochat.IUserData,
    connected: boolean,
    exceptUserId?: string
  ): void {
    this.broadcastToAll({ notification: { userConnectionStatus: { user, connected } } }, exceptUserId)
  }

  // ---- Broadcast helpers ---------------------------------------------------

  /** Sends to every user with a name. Others haven't passed the version and password checks yet. */
  private broadcastToAll(message: portochat.IPortoChatMessage, exceptUserId?: string): void {
    for (const user of this.users.listNamed()) {
      if (user.id !== exceptUserId) user.peer.send(message)
    }
  }

  private broadcastToChannel(
    channelName: string,
    exceptUserId: string,
    message: portochat.IPortoChatMessage
  ): void {
    for (const id of this.channels.getUsersInChannel(channelName) ?? []) {
      if (id !== exceptUserId) this.users.getById(id)?.peer.send(message)
    }
  }
}
