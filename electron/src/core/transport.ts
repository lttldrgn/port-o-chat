import type { portochat } from '@proto/portochat'

export type ConnectionState = 'disconnected' | 'connecting' | 'connected'

export interface ChatTransportEvents {
  message: [message: portochat.PortoChatMessage]
  stateChange: [state: ConnectionState, error?: Error]
}

/**
 * Transport-agnostic seam ChatSession is built on, so the same session logic
 * runs in the Electron main process (over TCP, main/net/tcpClient.ts) and the
 * browser build (over the native WebSocket, web/wsClient.ts).
 */
export interface ChatTransport {
  connect(host: string, port: number): Promise<void>
  /**
   * Exchanges keys with the server and encrypts the connection from then on.
   * Called right after the Hello was sent. Only raw TCP has this: a browser
   * has no RSA without crypto.subtle, and can use wss:// through a proxy.
   */
  secure?(): Promise<void>
  send(message: portochat.IPortoChatMessage): void
  disconnect(): void
  getState(): ConnectionState
  on<K extends keyof ChatTransportEvents>(
    event: K,
    listener: (...args: ChatTransportEvents[K]) => void
  ): void
}
