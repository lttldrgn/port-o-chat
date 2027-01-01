import { ChannelRegistry } from './channelRegistry'
import { GroupManager } from './groupManager'
import { KeepaliveTimer } from './keepalive'
import { ChatRouter } from './router'
import { UserRegistry } from './userRegistry'

/**
 * Owns the shared chat "world": users, channels, the router, and the
 * keepalive timer. Lifted out of what used to be TcpChatServer's own
 * constructor so that multiple listeners (raw TCP, WebSocket) can feed the
 * same registries — a client connected via either transport shows up in
 * the same UserRegistry and sees the other normally, with zero changes to
 * router.ts/userRegistry.ts/channelRegistry.ts, since PeerConnection was
 * already transport-agnostic.
 */
export class ChatCore {
  readonly users = new UserRegistry()
  readonly channels = new ChannelRegistry()
  private readonly timers = new Set<ReturnType<typeof setTimeout>>()
  readonly router = new ChatRouter(
    this.users,
    this.channels,
    new GroupManager((task, delayMs) => this.schedule(task, delayMs))
  )
  private readonly keepalive = new KeepaliveTimer(this.users)

  start(): void {
    this.keepalive.start()
  }

  /** Null clears it. A live change only gates future SetUserName attempts — it never kicks anyone already connected. */
  setPassword(password: string | null): void {
    this.router.setPassword(password)
  }

  stop(): void {
    this.keepalive.stop()
    for (const timer of this.timers) clearTimeout(timer)
    this.timers.clear()
  }

  private schedule(task: () => void, delayMs: number): void {
    const timer = setTimeout(() => {
      this.timers.delete(timer)
      task()
    }, delayMs)
    this.timers.add(timer)
  }
}
