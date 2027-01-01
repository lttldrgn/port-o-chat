import type { portochat } from '@proto/portochat'
import type { PeerConnection } from './peer'

/** In-memory fake PeerConnection for unit tests — no real socket involved. */
export class FakePeer implements PeerConnection {
  readonly sent: portochat.IPortoChatMessage[] = []
  closed = false
  offeredKeys = 0
  encrypted = false

  constructor(readonly remoteHost: string = '127.0.0.1') {}

  send(message: portochat.IPortoChatMessage): void {
    this.sent.push(message)
  }

  sendLast(message: portochat.IPortoChatMessage): void {
    this.sent.push(message)
    this.closed = true
  }

  close(): void {
    this.closed = true
  }

  offerKey(): void {
    this.offeredKeys++
  }

  enableEncryption(): void {
    this.encrypted = true
  }

  last(): portochat.IPortoChatMessage | undefined {
    return this.sent[this.sent.length - 1]
  }

  /** Returns everything that was sent, and forgets it. */
  take(): portochat.IPortoChatMessage[] {
    return this.sent.splice(0)
  }
}
