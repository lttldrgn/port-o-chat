import { EXTENSIONS_VERSION, PROTOCOL_VERSION } from '@shared/constants'
import { portochat } from '@proto/portochat'
import { TypedEmitter } from './emitter'
import type { ChatTransport, ConnectionState } from './transport'

const RequestType = portochat.Request.RequestType
const ErrorType = portochat.ErrorMessage.ErrorType
const HANDSHAKE_TIMEOUT_MS = 10_000

interface SessionEvents extends Record<string, unknown[]> {
  stateChange: [state: ConnectionState, error?: Error]
  message: [message: portochat.PortoChatMessage]
}

/** Gets the messages during the handshake. */
interface Waiter {
  handle: (message: portochat.PortoChatMessage) => void
  reject: (err: Error) => void
}

const INCOMPATIBLE_MESSAGE =
  "This server uses another version of Port-O-Chat that this one can't connect to. Please update the older one."

/**
 * One connection to a server: the handshake, and the plain requests.
 * Equivalent to the Java ServerConnection.java. Encryption of the chat
 * messages is layered on top by ChatController (see core/mls).
 *
 * Emits:
 *   'stateChange' (state: ConnectionState, error?: Error) — 'connected' only after the handshake
 *   'message'     (message: portochat.PortoChatMessage)   — everything after the handshake
 */
export class ChatSession extends TypedEmitter<SessionEvents> {
  private waiter: Waiter | null = null
  private ready = false
  private supportsExtensions = false

  constructor(private readonly client: ChatTransport) {
    super()
    this.client.on('stateChange', (state: ConnectionState, error?: Error) => {
      if (state === 'disconnected') {
        this.ready = false
        this.waiter?.reject(error ?? new Error('The server closed the connection.'))
      }
      if (state !== 'connected') this.emit('stateChange', state, error)
    })
    this.client.on('message', (message: portochat.PortoChatMessage) => this.handleMessage(message))
  }

  private handleMessage(message: portochat.PortoChatMessage): void {
    if (message.ping) {
      // Reply immediately, same as the Java client. This must never depend on
      // the renderer being alive or responsive — a slow UI thread must not
      // cause a keepalive timeout.
      this.client.send({ pong: { timestamp: message.ping.timestamp ?? 0 } })
    } else if (this.waiter) {
      this.waiter.handle(message)
    } else if (this.ready) {
      this.emit('message', message)
    }
  }

  /**
   * Connects, checks the protocol version, encrypts the connection if the
   * transport can, and submits the join password. Does NOT set a username,
   * which is a separate call to setUsername().
   *
   * @returns False if the server wants another password
   */
  async connect(host: string, port: number, password: string): Promise<boolean> {
    let passwordAccepted = true
    try {
      await this.client.connect(host, port)

      const hello = this.waitFor((message) => {
        if (message.errorMessage?.errorType === ErrorType.IncompatibleVersion) {
          throw new Error(INCOMPATIBLE_MESSAGE)
        }
        return message.hello ?? undefined
      })
      // Both can fail when the connection is lost, but only the first is awaited then
      hello.catch(() => {})
      this.client.send({
        hello: { protocolVersion: PROTOCOL_VERSION, extensions: EXTENSIONS_VERSION }
      })
      // A server from before there was a version check never sends a Hello.
      // It can still offer a key, so check the version first.
      const secured = this.client.secure?.()
      secured?.catch(() => {})
      const { protocolVersion, extensions } = await hello
      if (protocolVersion !== PROTOCOL_VERSION) throw new Error(INCOMPATIBLE_MESSAGE)
      await withTimeout(secured ?? Promise.resolve())

      this.supportsExtensions = (extensions ?? 0) > 0
      if (this.supportsExtensions) passwordAccepted = await this.submitPassword(password)
      this.ready = true
      this.emit('stateChange', 'connected')
    } catch (err) {
      this.client.disconnect()
      throw err
    }
    return passwordAccepted
  }

  /** Java servers have no join password, and wouldn't answer. */
  private async submitPassword(password: string): Promise<boolean> {
    const verdict = this.waitFor((message) => {
      let accepted: boolean | undefined
      if (message.notification?.passwordAccepted) accepted = true
      else if (message.errorMessage?.errorType === ErrorType.IncorrectPassword) accepted = false
      return accepted
    })
    this.client.send({
      request: { requestType: RequestType.SetJoinPassword, stringRequestData: { value: password } }
    })
    return verdict
  }

  /** Skips messages until `check` returns something or throws. */
  private waitFor<T>(check: (message: portochat.PortoChatMessage) => T | undefined): Promise<T> {
    const result = new Promise<T>((resolve, reject) => {
      this.waiter = {
        reject,
        handle: (message) => {
          try {
            const value = check(message)
            if (value !== undefined) {
              this.waiter = null
              resolve(value)
            }
          } catch (err) {
            this.waiter = null
            reject(err as Error)
          }
        }
      }
    })
    return withTimeout(result)
  }

  disconnect(): void {
    this.client.disconnect()
  }

  send(message: portochat.IPortoChatMessage): void {
    this.client.send(message)
  }

  setUsername(name: string): void {
    this.sendRequest(RequestType.SetUserName, name)
  }

  joinChannel(channel: string): void {
    this.sendRequest(RequestType.ChannelJoin, channel)
  }

  partChannel(channel: string): void {
    this.client.send({ notification: { channelPart: { channel } } })
  }

  /** The server enforces creator-only authorization; a rejection comes back as an ErrorMessage. */
  setChannelTopic(channel: string, topic: string): void {
    if (this.supportsExtensions) this.client.send({ channelTopic: { channel, topic } })
  }

  requestChannelList(): void {
    this.sendRequest(RequestType.ChannelList)
  }

  requestChannelUserList(channel: string): void {
    this.sendRequest(RequestType.ChannelUserList, channel)
  }

  requestUserList(): void {
    this.sendRequest(RequestType.UserList)
  }

  private sendRequest(requestType: portochat.Request.RequestType, value?: string): void {
    this.client.send({
      request: { requestType, stringRequestData: value !== undefined ? { value } : undefined }
    })
  }
}

async function withTimeout<T>(promise: Promise<T>): Promise<T> {
  let timer: ReturnType<typeof setTimeout> | undefined
  const timeout = new Promise<never>((_resolve, reject) => {
    timer = setTimeout(
      () => reject(new Error('The server did not answer. It may use an older version of Port-O-Chat.')),
      HANDSHAKE_TIMEOUT_MS
    )
  })
  try {
    return await Promise.race([promise, timeout])
  } finally {
    clearTimeout(timer)
  }
}
