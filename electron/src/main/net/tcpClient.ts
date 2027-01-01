import { EventEmitter } from 'node:events'
import net from 'node:net'
import { portochat } from '@proto/portochat'
import { decodeFrame, encodeFrame } from '@core/codec'
import { FrameStreamParser } from '@core/framing'
import type { ChatTransport, ConnectionState } from '@core/transport'
import { ConnectionCipher, getClientKeys, openConnectionKey, type ClientKeys } from './connectionCrypto'

const RequestType = portochat.Request.RequestType
const ResponseType = portochat.Response.ResponseType

interface KeyExchange {
  keys: ClientKeys
  resolve: () => void
  reject: (err: Error) => void
}

/**
 * ChatTransport of the desktop app, over the raw TCP protocol that servers of
 * this app and of the Java app both speak. Used identically for joining a
 * server and for the host's own loopback connection to its own server.
 *
 * Emits:
 *   'message'    (message: portochat.PortoChatMessage)
 *   'stateChange' (state: ConnectionState, error?: Error)
 */
export class TcpClient extends EventEmitter implements ChatTransport {
  private socket: net.Socket | null = null
  private parser = new FrameStreamParser()
  private state: ConnectionState = 'disconnected'
  private cipher: ConnectionCipher | undefined
  private keyExchange: KeyExchange | null = null

  connect(host: string, port: number): Promise<void> {
    return new Promise((resolve, reject) => {
      this.setState('connecting')
      const socket = new net.Socket()
      this.socket = socket

      const onInitialError = (err: Error): void => {
        this.socket = null
        this.setState('disconnected', err)
        reject(err)
      }

      const onInitialClose = (): void => reject(new Error('The connection was cancelled'))

      socket.once('error', onInitialError)
      socket.once('close', onInitialClose)
      socket.connect(port, host, () => {
        socket.off('error', onInitialError)
        socket.off('close', onInitialClose)
        socket.setNoDelay(true)
        this.wireSocket(socket)
        this.setState('connected')
        resolve()
      })
    })
  }

  async secure(): Promise<void> {
    const keys = await getClientKeys()
    await new Promise<void>((resolve, reject) => {
      if (this.state !== 'connected') {
        reject(new Error('The server closed the connection'))
        return
      }
      this.keyExchange = { keys, resolve, reject }
      this.send({
        request: { requestType: RequestType.SetUserPublicKey, byteData: keys.publicKey }
      })
    })
  }

  private wireSocket(socket: net.Socket): void {
    socket.on('data', (chunk: Buffer) => {
      try {
        for (const frame of this.parser.push(chunk)) {
          const message = decodeFrame(frame, this.cipher)
          if (message?.request?.requestType === RequestType.SetServerSharedKey) {
            this.handleServerKey(message.request)
          } else if (message) {
            this.emit('message', message)
          }
        }
      } catch (err) {
        this.disconnectDueToError(err as Error)
      }
    })

    socket.on('close', () => {
      if (this.state !== 'disconnected') this.setState('disconnected')
    })

    // 'close' always follows 'error' for a socket; cleanup happens there.
    socket.on('error', () => {})
  }

  private handleServerKey(request: portochat.IRequest): void {
    const exchange = this.keyExchange
    if (!exchange) return
    const key = openConnectionKey(exchange.keys.privateKey, request.byteData ?? new Uint8Array())
    // The last unencrypted message
    this.send({
      response: { requestId: request.requestId, responseType: ResponseType.ServerKeyAccepted }
    })
    this.cipher = new ConnectionCipher(key)
    this.keyExchange = null
    exchange.resolve()
  }

  private disconnectDueToError(err: Error): void {
    this.socket?.destroy()
    this.socket = null
    this.setState('disconnected', err)
  }

  send(message: portochat.IPortoChatMessage): void {
    if (this.state !== 'connected' || !this.socket) return
    this.socket.write(encodeFrame(message, this.cipher))
  }

  disconnect(): void {
    this.socket?.destroy()
    this.socket = null
    if (this.state !== 'disconnected') this.setState('disconnected')
  }

  getState(): ConnectionState {
    return this.state
  }

  private setState(state: ConnectionState, error?: Error): void {
    this.state = state
    if (state === 'disconnected') {
      this.keyExchange?.reject(error ?? new Error('The server closed the connection'))
      this.keyExchange = null
    }
    this.emit('stateChange', state, error)
  }
}
