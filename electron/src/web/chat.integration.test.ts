import net from 'node:net'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { encodeFrame } from '@core/codec'
import { FrameStreamParser } from '@core/framing'
import { MemoryKeyStorage } from '@core/mls/identity'
import { IPC_EVENT } from '@shared/ipc-contract'
import { WebSocket } from 'ws'
import { HostServer } from '../main/net/hostServer'
import { TcpClient } from '../main/net/tcpClient'
import { TestClient, until } from '../main/net/testClient'
import { BrowserWsClient } from './wsClient'

/** How the desktop app and the browser connect. */
const TRANSPORTS = { tcp: () => new TcpClient(), ws: () => new BrowserWsClient() }
type TestTransport = keyof typeof TRANSPORTS

/**
 * Complete clients chatting over a real server and real sockets, with all
 * encryption. Only the user interface is missing. scripts/java-interop does
 * the same with the Java app.
 */
describe('chat', () => {
  let server: HostServer
  let port: number
  const clients: TestClient[] = []

  beforeEach(async () => {
    vi.spyOn(console, 'warn').mockImplementation(() => {})
    vi.stubGlobal('WebSocket', WebSocket)
    vi.stubGlobal('location', { protocol: 'http:' })
    server = new HostServer({ webRoot: '/nonexistent' })
    port = (await server.listen(0, '127.0.0.1')).port
  })

  afterEach(() => {
    for (const client of clients.splice(0)) client.chat.disconnect()
    server.close()
    vi.restoreAllMocks()
    vi.unstubAllGlobals()
  })

  async function login(
    name: string,
    transport: TestTransport = 'tcp',
    keys = new MemoryKeyStorage()
  ): Promise<TestClient> {
    const client = new TestClient(TRANSPORTS[transport], keys)
    clients.push(client)
    await client.login(port, name)
    return client
  }

  /** Joins one after the other, and waits until everybody is in the encrypted group. */
  async function join(channel: string, ...members: TestClient[]): Promise<void> {
    for (const member of members) {
      member.chat.joinChannel(channel)
      await until(`joining ${channel}`, () => member.statusOf(channel) === 'encrypted')
    }
    // Every member can be in a group of its own epoch until this works
    for (const member of members) {
      const text = `test ${Math.random()}`
      const name = names.get(member)!
      await until(`messages from ${name}`, () => {
        void member.say(channel, text)
        return members.every((other) => other.messages.includes(`${channel} ${name}: ${text}`))
      })
    }
  }
  const names = new Map<TestClient, string>()

  async function loginAll(...list: [string, TestTransport][]): Promise<TestClient[]> {
    const result: TestClient[] = []
    for (const [name, transport] of list) {
      const client = await login(name, transport)
      names.set(client, name)
      result.push(client)
    }
    return result
  }

  it('works in a channel with desktop and browser clients', async () => {
    const [alice, bob, carol] = await loginAll(['alice', 'tcp'], ['bob', 'ws'], ['carol', 'tcp'])
    await join('#general', alice!, bob!, carol!)
    await bob!.say('#general', 'hello ü', false)
    await carol!.say('#general', 'waves', true)
    for (const client of [alice!, bob!, carol!]) {
      await client.untilMessage('#general bob: hello ü')
      await client.untilMessage('#general carol: /me waves')
    }
  })

  it('sends the first messages of a direct conversation once it is ready', async () => {
    const [alice, bob] = await loginAll(['alice', 'ws'], ['bob', 'tcp'])
    await alice!.say('bob', 'one')
    await alice!.say('bob', 'two')
    expect(alice!.messages).toEqual(['alice: one', 'alice: two'])
    await bob!.untilMessage('alice: two')
    expect(bob!.messages).toEqual(['alice: one', 'alice: two'])
    await bob!.say('alice', 'three')
    await alice!.untilMessage('bob: three')
    expect(alice!.statusOf('bob')).toBe('encrypted')
    expect(bob!.chat.getUserKeys('alice').known).toBe(alice!.chat.getUserKeys('alice').known)
  })

  it('delivers messages to oneself without the server', async () => {
    const alice = await login('alice')
    await alice.say('alice', 'note')
    expect(alice.messages).toEqual(['alice: note'])
  })

  it('never lets the server see what is written', async () => {
    const [alice, bob] = await loginAll(['alice', 'ws'], ['bob', 'ws'])
    const seen: string[] = []
    const original = server.core.router.handleMessage.bind(server.core.router)
    server.core.router.handleMessage = (peer, message) => {
      seen.push(Buffer.from(JSON.stringify(message)).toString())
      if (message.chatMessage) {
        seen.push(Buffer.from(message.chatMessage.encryptedContent ?? []).toString('latin1'))
      }
      original(peer, message)
    }
    await alice!.say('bob', 'top secret')
    await bob!.untilMessage('alice: top secret')
    expect(seen.length).toBeGreaterThan(1)
    expect(seen.join()).not.toContain('secret')
  })

  it('encrypts TCP connections', async () => {
    const received: Buffer[] = []
    const proxy = net.createServer((socket) => {
      const upstream = net.connect(port, '127.0.0.1')
      socket.on('data', (data: Buffer) => {
        received.push(data)
        upstream.write(data)
      })
      upstream.on('data', (data) => {
        received.push(data)
        socket.write(data)
      })
      upstream.on('error', () => {})
      socket.on('error', () => {})
      socket.on('close', () => upstream.destroy())
    })
    await new Promise<void>((resolve) => proxy.listen(0, '127.0.0.1', resolve))
    const client = new TestClient()
    clients.push(client)
    await client.login((proxy.address() as net.AddressInfo).port, 'incognito')
    client.chat.joinChannel('#hidden')
    await until('the group', () => client.statusOf('#hidden') === 'encrypted')
    proxy.close()
    const traffic = Buffer.concat(received).toString('latin1')
    expect(traffic).not.toContain('incognito')
    expect(traffic).not.toContain('#hidden')
  })

  it('goes on after members leave, disconnect and come back', async () => {
    const [alice, bob, carol] = await loginAll(['alice', 'tcp'], ['bob', 'tcp'], ['carol', 'ws'])
    await join('#general', alice!, bob!, carol!)

    alice!.chat.partChannel('#general')
    await bob!.say('#general', 'without alice')
    await carol!.untilMessage('#general bob: without alice')
    bob!.chat.disconnect()
    await join('#general', carol!, alice!)
    expect(alice!.messages).not.toContain('#general bob: without alice')
  })

  it('continues channels and direct conversations under a new name', async () => {
    const [alice, bob] = await loginAll(['alice', 'tcp'], ['bob', 'ws'])
    await join('#general', alice!, bob!)
    await alice!.say('bob', 'before')
    await bob!.untilMessage('alice: before')

    expect(await alice!.setNickname('alicia')).toEqual({ success: true, name: 'alicia' })
    names.set(alice!, 'alicia')
    await until('the new name', () => bob!.users.has('alicia') && !bob!.users.has('alice'))
    await join('#general', bob!, alice!)
    await bob!.say('alicia', 'hi')
    await alice!.untilMessage('bob: hi')
    await alice!.say('bob', 'after')
    await bob!.untilMessage('alicia: after')
  })

  it('blocks a user whose key has changed until the new one is accepted', async () => {
    const aliceKeys = new MemoryKeyStorage()
    const alice = await login('alice', 'tcp', aliceKeys)
    const bob = await login('bob')
    await alice.say('bob', 'hi')
    await bob.untilMessage('alice: hi')
    bob.chat.disconnect()

    const impostor = await login('bob') // another device, or somebody else
    await until('the new bob', () => alice.users.get('bob') === impostor.id)
    await alice.say('bob', 'for the real bob')
    await until('the warning', () => alice.encryption.usersWithChangedKeys.includes('bob'))
    expect(alice.statusOf('bob')).toBe('blocked')
    const errorCount = alice.errors.length
    await alice.say('bob', 'again')
    expect(alice.errors).toHaveLength(errorCount + 1)
    expect(impostor.messages).toEqual([])

    const keys = alice.chat.getUserKeys('bob')
    expect(keys.known).toBe(bob.chat.getUserKeys('bob').known ?? keys.known)
    expect(keys.changed).toBe(impostor.chat.getUserKeys('bob').known)
    expect(await alice.chat.acceptUserKey('bob', keys.changed!)).toBe(true)
    expect(alice.encryption.usersWithChangedKeys).toEqual([])
    await until('a working conversation', () => alice.statusOf('bob') === 'encrypted')
    await alice.say('bob', 'welcome back')
    await impostor.untilMessage('alice: welcome back')
  })

  it('recognizes users that come back with the same key', async () => {
    const keys = new MemoryKeyStorage()
    const alice = await login('alice')
    const bob = await login('bob', 'tcp', keys)
    await alice.say('bob', 'hi')
    await bob.untilMessage('alice: hi')
    bob.chat.disconnect()
    const again = await login('bob', 'ws', keys)
    await until('bob', () => alice.users.get('bob') === again.id)
    await again.say('alice', 'back')
    await alice.untilMessage('bob: back')
    expect(alice.encryption.usersWithChangedKeys).toEqual([])
  })

  it('supports topics, for the creator only', async () => {
    const [alice, bob] = await loginAll(['alice', 'tcp'], ['bob', 'ws'])
    await join('#general', alice!, bob!)
    alice!.chat.setChannelTopic('#general', 'chat about stuff')
    await until('the topic', () =>
      bob!.events.some(
        (e) =>
          e.channel === IPC_EVENT.channelTopicChanged &&
          (e.payload as { topic: string }).topic === 'chat about stuff'
      )
    )
    bob!.chat.setChannelTopic('#general', 'nope')
    await until('the refusal', () => bob!.errors.some((e) => e.includes('creator')))
    bob!.chat.requestChannelList()
    await until('the list', () => bob!.channels().length === 1)
    expect(bob!.channels()).toEqual([
      { name: '#general', creatorId: alice!.id, topic: 'chat about stuff' }
    ])
  })

  it('supports a join password', async () => {
    server.core.setPassword('hunter2')
    for (const transport of ['tcp', 'ws'] as const) {
      const client = new TestClient(TRANSPORTS[transport])
      clients.push(client)
      expect(await client.connect(port, '')).toBe(false)
      expect(await client.connect(port, 'wrong')).toBe(false)
      expect(await client.connect(port, 'hunter2')).toBe(true)
      expect((await client.setNickname(`user-${transport}`)).success).toBe(true)
    }
  })

  it('reports names that are taken or invalid, and then accepts another one', async () => {
    await login('alice')
    const client = new TestClient(TRANSPORTS.ws)
    clients.push(client)
    await client.connect(port)
    expect(await client.setNickname('alice')).toEqual({ success: false, name: 'alice' })
    expect((await client.setNickname('x'.repeat(25))).error).toBeTruthy()
    expect((await client.setNickname('bob')).success).toBe(true)
  })

  it('explains when nothing listens, or the server has another version', async () => {
    const client = new TestClient()
    clients.push(client)
    await expect(client.connect(1)).rejects.toThrow()

    for (const answer of [
      { hello: { protocolVersion: 3 } },
      { errorMessage: { errorType: 2 } } // IncompatibleVersion
    ]) {
      const other = net.createServer((socket) => {
        const parser = new FrameStreamParser()
        socket.on('error', () => {})
        socket.on('data', (data: Buffer) => {
          if (parser.push(data).length > 0) socket.write(encodeFrame(answer))
        })
      })
      await new Promise<void>((resolve) => other.listen(0, '127.0.0.1', resolve))
      const otherPort = (other.address() as net.AddressInfo).port
      await expect(client.connect(otherPort)).rejects.toThrow('another version')
      other.close()
    }
  })
})
