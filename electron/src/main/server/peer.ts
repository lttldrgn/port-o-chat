import type { portochat } from '@proto/portochat'

/**
 * Transport-agnostic connection abstraction. The real implementation
 * (net/framedPeer.ts) wraps a socket + framing/codec; tests use a plain
 * in-memory fake. Keeps server/router.ts unit-testable without real sockets.
 */
export interface PeerConnection {
  send(message: portochat.IPortoChatMessage): void
  /** Sends one more message and then closes the connection. */
  sendLast(message: portochat.IPortoChatMessage): void
  close(): void
  /** Hands the client a key for this connection, encrypted with its public key. */
  offerKey(clientPublicKey: Uint8Array): void
  /** Encrypts everything from now on. Call when the client has accepted the key. */
  enableEncryption(): void
  readonly remoteHost: string
}
