import { ChatController } from '@core/chatController'
import { MemoryKeyStorage, type KeyStorage } from '@core/mls/identity'
import type { ChatTransport } from '@core/transport'
import { IPC_EVENT } from '@shared/ipc-contract'
import type {
  ChannelDto,
  ChatMessageDto,
  EncryptionStateEvent,
  ErrorEvent,
  IdentityEvent,
  NameResultEvent,
  UserConnectionStatusEvent,
  UserDto
} from '@shared/protocolTypes'
import { TcpClient } from './tcpClient'

/** A complete client without the user interface, for tests. By default it connects like the desktop app. */
export class TestClient {
  readonly chat: ChatController
  readonly events: { channel: string; payload: unknown }[] = []
  readonly users = new Map<string, string>()
  /** Every message shown, as "destination sender: text". */
  readonly messages: string[] = []
  readonly errors: string[] = []
  encryption: EncryptionStateEvent = { statuses: [], usersWithChangedKeys: [] }
  id = ''

  constructor(
    createTransport: () => ChatTransport = () => new TcpClient(),
    keyStorage: KeyStorage = new MemoryKeyStorage()
  ) {
    this.chat = new ChatController({
      keyStorage,
      createTransport,
      emit: (channel, payload) => this.record(channel, payload)
    })
  }

  private record(channel: string, payload: unknown): void {
    this.events.push({ channel, payload })
    if (channel === IPC_EVENT.identity) {
      this.id = (payload as IdentityEvent).userId
    } else if (channel === IPC_EVENT.encryptionState) {
      this.encryption = payload as EncryptionStateEvent
    } else if (channel === IPC_EVENT.errorGeneric) {
      this.errors.push((payload as ErrorEvent).message)
    } else if (channel === IPC_EVENT.userList) {
      for (const user of (payload as [UserDto[]])[0]) this.users.set(user.name, user.id)
    } else if (channel === IPC_EVENT.userConnectionStatus) {
      const { user, connected } = payload as UserConnectionStatusEvent
      if (connected) this.users.set(user.name, user.id)
      else this.users.delete(user.name)
    } else if (channel === IPC_EVENT.chatMessage) {
      const m = payload as ChatMessageDto
      const destination = m.isChannel ? `${m.destinationId} ` : ''
      this.messages.push(`${destination}${m.senderName}: ${m.isAction ? '/me ' : ''}${m.message}`)
    }
  }

  async connect(port: number, password = ''): Promise<boolean> {
    return (await this.chat.connect('127.0.0.1', port, password)).passwordAccepted
  }

  async setNickname(name: string): Promise<NameResultEvent> {
    const seen = this.events.length
    this.chat.setNickname(name)
    const find = (): NameResultEvent | undefined =>
      this.events.slice(seen).find((e) => e.channel === IPC_EVENT.nameResult)?.payload as
        | NameResultEvent
        | undefined
    await until(`an answer for the name ${name}`, () => !!find())
    return find()!
  }

  async login(port: number, name: string, password = ''): Promise<void> {
    const accepted = await this.connect(port, password)
    if (!accepted || !(await this.setNickname(name)).success) throw new Error(`login of ${name} failed`)
  }

  /** Sends to a channel, or to a user by name. */
  async say(to: string, text: string, isAction = false): Promise<void> {
    const isChannel = to.startsWith('#')
    if (!isChannel) await until(`user ${to}`, () => this.users.has(to))
    const destinationId = isChannel ? to : this.users.get(to)!
    await this.chat.sendMessage({ destinationId, isChannel, text, isAction })
  }

  statusOf(to: string): string | undefined {
    const id = to.startsWith('#') ? to : this.users.get(to)
    return this.encryption.statuses.find((status) => status.destinationId === id)?.status
  }

  async untilMessage(message: string): Promise<void> {
    await until(
      `"${message}", got ${JSON.stringify(this.messages)}, errors ${JSON.stringify(this.errors)}`,
      () => this.messages.includes(message)
    )
  }

  channels(): ChannelDto[] {
    const lists = this.events.filter((e) => e.channel === IPC_EVENT.channelList)
    return (lists[lists.length - 1]?.payload as ChannelDto[] | undefined) ?? []
  }
}

/** Waits until something is true. */
export async function until(what: string, condition: () => boolean, timeoutMs = 10_000): Promise<void> {
  const end = Date.now() + timeoutMs
  while (!condition()) {
    if (Date.now() > end) throw new Error(`timed out waiting for ${what}`)
    await new Promise((resolve) => setTimeout(resolve, 5))
  }
}
