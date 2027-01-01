import { CodecError, decodeFrame, encodeFrame } from '@core/codec'
import { FrameStreamParser } from '@core/framing'
import { portochat } from '@proto/portochat'
import type { ChatCore } from '../server/chatCore'
import type { PeerConnection } from '../server/peer'
import { ConnectionCipher, createConnectionKey } from './connectionCrypto'

export interface FramedTransport {
  remoteHost: string
  readonly destroyed: boolean
  write(bytes: Buffer): void
  /** Closes the connection once everything is sent. */
  end(): void
  destroy(): void
}

export interface FramedPeerHandle {
  onBytes(chunk: Buffer): void
  onClose(): void
}

/** How long a client gets to read the last message before it is cut off. */
const END_TIMEOUT_MS = 5_000

/**
 * Shared byte-stream <-> router glue: parser.push -> decodeFrame ->
 * router.handleMessage, connection encryption, and disconnect handling that
 * fires exactly once. Used identically by the raw-TCP listener
 * (net/tcpListener.ts) and the WebSocket listener (net/wsListener.ts).
 */
export function attachFramedPeer(core: ChatCore, transport: FramedTransport): FramedPeerHandle {
  const parser = new FrameStreamParser()
  let closed = false
  let ending = false
  /** Set when the client was offered a key, which it may not have accepted yet. */
  let offered: ConnectionCipher | undefined
  let cipher: ConnectionCipher | undefined

  const peer: PeerConnection = {
    remoteHost: transport.remoteHost,
    send: (message) => {
      if (closed || ending || transport.destroyed) return
      try {
        transport.write(encodeFrame(message, cipher))
      } catch (err) {
        // Too large, which a client can cause for others with what it makes
        // us pass on. Drop the message rather than those innocent peers.
        // eslint-disable-next-line no-console
        console.error('attachFramedPeer: failed to encode outgoing message', err)
        if (!(err instanceof CodecError)) transport.destroy()
      }
    },
    sendLast: (message) => {
      peer.send(message)
      ending = true
      transport.end()
      setTimeout(() => transport.destroy(), END_TIMEOUT_MS).unref()
    },
    close: () => transport.destroy(),
    offerKey: (clientPublicKey) => {
      // Another key after the first would be unreadable for the client
      if (offered) return
      const { key, encryptedKey } = createConnectionKey(clientPublicKey)
      offered = new ConnectionCipher(key)
      peer.send({
        request: {
          requestType: portochat.Request.RequestType.SetServerSharedKey,
          byteData: encryptedKey
        }
      })
    },
    enableEncryption: () => {
      cipher = offered
    }
  }

  core.router.handleConnect(peer, peer.remoteHost)

  return {
    onBytes(chunk: Buffer): void {
      if (ending) return
      try {
        // FramingError: unrecoverable stream corruption. Never attempt to
        // resync a corrupt length-prefixed stream — just close it.
        // CodecError, or an unusable key: malformed/hostile payload.
        for (const frame of parser.push(chunk)) {
          const message = ending ? null : decodeFrame(frame, cipher)
          if (message) core.router.handleMessage(peer, message)
        }
      } catch {
        transport.destroy()
      }
    },
    onClose(): void {
      if (closed) return
      closed = true
      core.router.handleDisconnect(peer)
    }
  }
}
