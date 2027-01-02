// Plain, JSON-safe DTOs shared between main and renderer. No protobuf, no
// Buffer/KeyObject, no Node APIs — safe for the renderer bundle.

export interface UserDto {
  id: string
  name: string
}

export interface ChatMessageDto {
  /** Client-generated, for React list keys — not a protocol field. */
  clientMessageId: string
  senderId: string
  /** From the sender's signature, so the server can't make it up. */
  senderName: string
  destinationId: string
  isChannel: boolean
  isAction: boolean
  message: string
  timestamp: number
}

export interface ChannelDto {
  name: string
  /** Empty if the server doesn't support topics. */
  creatorId: string
  topic: string
}

export interface ChannelTopicChangedEvent {
  channel: string
  topic: string
}

export interface ConnectionStatusEvent {
  state: 'disconnected' | 'connecting' | 'connected'
  error?: string
}

export interface AppConfig {
  windowWidth?: number
  windowHeight?: number
  lastNickname?: string
  lastHost?: string
  lastPort?: number
}

export interface SendMessageParams {
  destinationId: string
  isChannel: boolean
  text: string
  isAction?: boolean
}

export interface ChannelJoinPartEvent {
  channel: string
  userId: string
  joined: boolean
  /** True if the user left because the connection ended. */
  disconnected?: boolean
}

export interface UserConnectionStatusEvent {
  user: UserDto
  connected: boolean
}

export interface NameResultEvent {
  success: boolean
  name: string
  /** Why the name was rejected, if not because it's in use. */
  error?: string
}

export interface ConnectResult {
  /** False if the server needs another password. Only disconnecting and connecting again helps then. */
  passwordAccepted: boolean
}

export interface ErrorEvent {
  message: string
}

/**
 * How well a conversation is protected at the moment. There is none for a
 * direct conversation without messages so far.
 */
export type EncryptionStatus =
  /** Messages wait until the encrypted group is ready. */
  | 'waiting'
  | 'encrypted'
  /** No messages can be sent, usually because of a changed key. */
  | 'blocked'

export interface EncryptionStatusDto {
  /** Name of the channel or id of the user. */
  destinationId: string
  isChannel: boolean
  status: EncryptionStatus
}

/** What is known about the encryption keys of all conversations. Replaces the previous one. */
export interface EncryptionStateEvent {
  statuses: EncryptionStatusDto[]
  /** Names of users that now have another key than the trusted one. */
  usersWithChangedKeys: string[]
}

/** The keys of a user in hex. */
export interface UserKeysDto {
  /** The trusted key, null if there is none yet. */
  known: string | null
  /** Another key the user has now, null if there is none. */
  changed: string | null
}

export interface HostStartResult {
  port: number
  lanAddresses: string[]
}

export interface HostLanInfoEvent {
  addresses: string[]
  port: number
}

export interface IdentityEvent {
  userId: string
  nickname: string
}
