import { mkdtempSync, rmSync, writeFileSync } from 'node:fs'
import net from 'node:net'
import { tmpdir } from 'node:os'
import { join } from 'node:path'
import { afterEach, beforeEach, describe, expect, it } from 'vitest'
import { WebSocket as WsTestClient } from 'ws'
import { WS_PATH } from '@shared/constants'
import { wrapFrame } from '@core/framing'
import { AddressInUseError, HostServer } from './hostServer'
import { TestClient } from './testClient'

/**
 * Real networking test: an actual HostServer listening on a real loopback
 * port. See src/web/chat.integration.test.ts for chatting over it.
 *
 * A nonexistent webRoot is used throughout — these tests exercise the chat
 * protocol, not static file serving (see httpStatic.ts for that), and a
 * missing webRoot is a supported, non-fatal state (serveStatic's
 * "not built yet" placeholder).
 */

const WEB_ROOT = '/nonexistent-web-root-for-tests'

function connectWs(port: number): Promise<WsTestClient> {
  return new Promise((resolve, reject) => {
    const ws = new WsTestClient(`ws://127.0.0.1:${port}${WS_PATH}`)
    ws.once('open', () => resolve(ws))
    ws.once('error', reject)
  })
}

/** Checks that a real client can still log in. */
async function expectLogin(port: number, clients: TestClient[]): Promise<void> {
  const client = new TestClient()
  clients.push(client)
  await client.login(port, 'still-works')
}

describe('HostServer (real sockets: raw TCP, WebSocket, and HTTP demuxed on one port)', () => {
  const servers: HostServer[] = []
  const clients: TestClient[] = []
  const wsClients: WsTestClient[] = []

  afterEach(() => {
    for (const c of clients) c.chat.disconnect()
    for (const w of wsClients) w.close()
    for (const s of servers) s.close()
    clients.length = 0
    wsClients.length = 0
    servers.length = 0
  })

  it('rejects a second server bound to the same port with AddressInUseError', async () => {
    const server1 = new HostServer({ webRoot: WEB_ROOT })
    servers.push(server1)
    const { port } = await server1.listen(0, '127.0.0.1')

    const server2 = new HostServer({ webRoot: WEB_ROOT })
    await expect(server2.listen(port, '127.0.0.1')).rejects.toBeInstanceOf(AddressInUseError)
  })

  it('closes a TCP connection that sends a malformed frame, without crashing the server', async () => {
    const server = new HostServer({ webRoot: WEB_ROOT })
    servers.push(server)
    const { port } = await server.listen(0, '127.0.0.1')

    const raw = net.connect(port, '127.0.0.1')
    await new Promise((resolve) => raw.once('connect', resolve))

    const closed = new Promise<void>((resolve) => raw.once('close', () => resolve()))
    raw.write(wrapFrame(Buffer.from([0xff, 0xff, 0xff, 0xff, 0xff, 0xff])))
    await closed

    // Server should still accept and serve a legitimate client afterwards.
    await expectLogin(port, clients)
  })

  it('handles a TCP connection that closes mid-frame, without crashing the server', async () => {
    const server = new HostServer({ webRoot: WEB_ROOT })
    servers.push(server)
    const { port } = await server.listen(0, '127.0.0.1')

    const raw = net.connect(port, '127.0.0.1')
    await new Promise((resolve) => raw.once('connect', resolve))
    const closed = new Promise<void>((resolve) => raw.once('close', () => resolve()))
    // Declares a 255-byte frame (the largest length whose high byte is
    // still 0x00, so HostServer's demux still routes it to the TCP path —
    // see hostServer.ts), then disconnects before sending any of the
    // promised payload. The parser should just buffer waiting for more
    // data (no throw), and the eventual close should clean up that
    // half-registered connection without affecting the server or other
    // clients.
    raw.write(Buffer.from([0x00, 0xff]))
    raw.end()
    await closed

    await expectLogin(port, clients)
  })

  it('serves the "not built yet" placeholder over plain HTTP when webRoot does not exist', async () => {
    const server = new HostServer({ webRoot: WEB_ROOT })
    servers.push(server)
    const { port } = await server.listen(0, '127.0.0.1')

    const response = await fetch(`http://127.0.0.1:${port}/`)
    expect(response.status).toBe(200)
    const text = await response.text()
    expect(text).toContain('build:web')
  })

  it('sends the CSP/security headers on every response, including the placeholder page', async () => {
    const server = new HostServer({ webRoot: WEB_ROOT })
    servers.push(server)
    const { port } = await server.listen(0, '127.0.0.1')

    const response = await fetch(`http://127.0.0.1:${port}/`)
    expect(response.headers.get('content-security-policy')).toContain("default-src 'self'")
    expect(response.headers.get('x-content-type-options')).toBe('nosniff')
  })

  describe('WebSocket Origin allowlist', () => {
    it('accepts an upgrade with no Origin header (clients that aren\'t browsers)', async () => {
      const server = new HostServer({ webRoot: WEB_ROOT })
      servers.push(server)
      const { port } = await server.listen(0, '127.0.0.1')

      // The `ws` package's own client (used by connectWs tests
      // throughout this file) never sends an Origin header by default —
      // already implicitly proven by every other WS test in this file
      // passing. This test asserts it explicitly instead of relying on that.
      const ws = await connectWs(port)
      wsClients.push(ws)
      expect(ws.readyState).toBe(ws.OPEN)
    })

    it('accepts an upgrade whose Origin host matches the request\'s own Host header (same-origin browser tab)', async () => {
      const server = new HostServer({ webRoot: WEB_ROOT })
      servers.push(server)
      const { port } = await server.listen(0, '127.0.0.1')

      const ws = new WsTestClient(`ws://127.0.0.1:${port}${WS_PATH}`, {
        headers: { Origin: `http://127.0.0.1:${port}` }
      })
      wsClients.push(ws)
      await new Promise<void>((resolve, reject) => {
        ws.once('open', () => resolve())
        ws.once('error', reject)
      })
      expect(ws.readyState).toBe(ws.OPEN)
    })

    it('rejects an upgrade whose Origin does not match the request\'s Host (a background tab from another site)', async () => {
      const server = new HostServer({ webRoot: WEB_ROOT })
      servers.push(server)
      const { port } = await server.listen(0, '127.0.0.1')

      const ws = new WsTestClient(`ws://127.0.0.1:${port}${WS_PATH}`, {
        headers: { Origin: 'https://evil.example' }
      })
      await new Promise<void>((resolve) => {
        ws.once('error', () => resolve())
        ws.once('unexpected-response', () => resolve())
        ws.once('close', () => resolve())
      })
      expect(ws.readyState).not.toBe(ws.OPEN)

      // Server should still be healthy afterwards for a legitimate client.
      const legit = await connectWs(port)
      wsClients.push(legit)
      expect(legit.readyState).toBe(legit.OPEN)
    })
  })

  it('closes a WebSocket connection that sends a message larger than the wire protocol ceiling', async () => {
    const server = new HostServer({ webRoot: WEB_ROOT })
    servers.push(server)
    const { port } = await server.listen(0, '127.0.0.1')

    const ws = await connectWs(port)
    wsClients.push(ws)
    const closed = new Promise<void>((resolve) => ws.once('close', () => resolve()))
    // MAX_FRAME_SIZE (65535) + 1024 is the configured maxPayload ceiling —
    // send comfortably past it in one WS message.
    ws.send(Buffer.alloc(70_000, 0x41))
    await closed

    // Server should still accept and serve a legitimate client afterwards.
    await expectLogin(port, clients)
  })

  describe('static file serving, with a real built webRoot', () => {
    let webRoot: string

    beforeEach(() => {
      webRoot = mkdtempSync(join(tmpdir(), 'portochat-webroot-'))
      writeFileSync(join(webRoot, 'index.html'), '<!doctype html><title>fixture index</title>')
      writeFileSync(join(webRoot, 'app.js'), 'console.log("fixture")')
      writeFileSync(join(webRoot, 'secret.txt'), 'not web-servable content')
    })

    afterEach(() => {
      rmSync(webRoot, { recursive: true, force: true })
    })

    it('serves index.html at the root with no-store caching', async () => {
      const server = new HostServer({ webRoot })
      servers.push(server)
      const { port } = await server.listen(0, '127.0.0.1')

      const response = await fetch(`http://127.0.0.1:${port}/`)
      expect(response.status).toBe(200)
      expect(response.headers.get('content-type')).toContain('text/html')
      expect(response.headers.get('cache-control')).toBe('no-store')
      expect(await response.text()).toContain('fixture index')
    })

    it('serves a real asset with an immutable cache header and the correct content-type', async () => {
      const server = new HostServer({ webRoot })
      servers.push(server)
      const { port } = await server.listen(0, '127.0.0.1')

      const response = await fetch(`http://127.0.0.1:${port}/app.js`)
      expect(response.status).toBe(200)
      expect(response.headers.get('content-type')).toContain('text/javascript')
      expect(response.headers.get('cache-control')).toContain('immutable')
      expect(await response.text()).toBe('console.log("fixture")')
    })

    it('falls back to index.html for an unknown path (client-routed SPA)', async () => {
      const server = new HostServer({ webRoot })
      servers.push(server)
      const { port } = await server.listen(0, '127.0.0.1')

      const response = await fetch(`http://127.0.0.1:${port}/some/deep/client/route`)
      expect(response.status).toBe(200)
      expect(await response.text()).toContain('fixture index')
    })

    it('never leaks a file outside webRoot for an encoded path-traversal attempt (%2e%2e)', async () => {
      const server = new HostServer({ webRoot })
      servers.push(server)
      const { port } = await server.listen(0, '127.0.0.1')

      // package.json exists a few levels up from webRoot (a fresh tmpdir) —
      // if traversal ever worked, this would leak it. %2e%2e survives
      // fetch()'s own URL normalization (which collapses a literal `../`
      // in the request path before it's ever sent) unlike an unencoded
      // attempt, so this is the meaningful case to test at the HTTP-client
      // level — serveStatic's own resolved-path check (httpStatic.ts) is
      // what's actually being exercised here, decoding %2e%2e to `..`
      // itself and then rejecting the escape.
      const response = await fetch(`http://127.0.0.1:${port}/%2e%2e/%2e%2e/%2e%2e/%2e%2e/package.json`)
      expect(response.status).toBe(200) // safe SPA-fallback to index.html, not a 200 that means "leaked"
      const text = await response.text()
      expect(text).not.toContain('port-o-chat-electron')
      expect(text).toContain('fixture index')
    })

    it('rejects non-GET/HEAD methods', async () => {
      const server = new HostServer({ webRoot })
      servers.push(server)
      const { port } = await server.listen(0, '127.0.0.1')

      const response = await fetch(`http://127.0.0.1:${port}/`, { method: 'POST' })
      expect(response.status).toBe(405)
    })
  })
})
