/**
 * Checks that this app works together with the real Java app: both kinds of
 * clients chat with each other, once over this app's server and once over the
 * Java app's. Takes about half a minute.
 *
 * Needs a JDK on the PATH, and the Java app's jar files:
 *
 *   git worktree add ../java-app master
 *   cd ../java-app
 *   ./gradlew installDist
 *
 * Usage, from the electron folder:
 *
 *   npm run test:java-interop -- <java-app>/build/install/<name>/lib
 */
import { execFileSync, spawn, type ChildProcessWithoutNullStreams } from 'node:child_process'
import { mkdtempSync, readdirSync, readFileSync, rmSync } from 'node:fs'
import net from 'node:net'
import { tmpdir } from 'node:os'
import { delimiter, join, resolve } from 'node:path'
import { createInterface } from 'node:readline'
import { WebSocket } from 'ws'
import { FileKeyStorage } from '../../src/main/config/keyStorage'
import { HostServer } from '../../src/main/net/hostServer'
import { TestClient, until } from '../../src/main/net/testClient'
import { MAX_MESSAGE_TEXT_LENGTH } from '../../src/shared/constants'
import type { ChatTransport } from '../../src/core/transport'

const libraries = process.argv[2]
const workFolder = mkdtempSync(join(tmpdir(), 'portochat-interop-'))
const classPath = [workFolder, join(resolve(libraries ?? '.'), '*')].join(delimiter)
const processes: ChildProcessWithoutNullStreams[] = []
let keyFolders = 0
let failures = 0

function startJava(...args: string[]): ChildProcessWithoutNullStreams {
  const child = spawn('java', ['-Xmx256m', '-cp', classPath, ...args])
  processes.push(child)
  // Only keep what helps with a failure
  child.stderr.on('data', (data: Buffer) => {
    if (process.env['VERBOSE']) process.stderr.write(data)
  })
  return child
}

/** What both kinds of clients can do, for running the same checks on all of them. */
interface Client {
  readonly name: string
  join(channel: string): void
  part(channel: string): void
  say(to: string, text: string, isAction?: boolean): Promise<void>
  /** Messages as "channel sender: text", without the channel for a direct one. */
  received(): string[]
  isReady(channel: string): Promise<boolean>
  /** The trusted and the changed key of a user. */
  keys(name: string): Promise<[string | null, string | null]>
  accept(name: string, key: string): Promise<void>
  knows(name: string): boolean
  close(): void
}

class JavaClient implements Client {
  readonly events: string[][] = []
  private readonly child: ChildProcessWithoutNullStreams

  constructor(
    port: number,
    readonly name: string,
    readonly keyFolder = join(workFolder, `keys-${keyFolders++}`)
  ) {
    this.child = startJava('InteropClient', String(port), name, keyFolder)
    createInterface({ input: this.child.stdout }).on('line', (line) => this.events.push(line.split('\t')))
  }

  static async login(port: number, name: string, keyFolder?: string): Promise<JavaClient> {
    const client = new JavaClient(port, name, keyFolder)
    await client.event('named', name)
    return client
  }

  command(...parts: string[]): void {
    this.child.stdin.write(`${parts.join('\t')}\n`)
  }

  /** Waits for an event that starts like this. Ignores the first `skip` events. */
  async event(...parts: string[]): Promise<string[]> {
    return this.eventAfter(0, ...parts)
  }

  private async eventAfter(skip: number, ...parts: string[]): Promise<string[]> {
    const find = (): string[] | undefined =>
      this.events.slice(skip).find((event) => parts.every((part, i) => event[i] === part))
    await until(`${this.name} to get ${parts.join(' ')}`, () => !!find(), 15_000)
    return find()!
  }

  private ask(command: string[], ...answer: string[]): Promise<string[]> {
    const seen = this.events.length
    this.command(...command)
    return this.eventAfter(seen, ...answer)
  }

  join(channel: string): void {
    this.command('join', channel)
  }
  part(channel: string): void {
    this.command('part', channel)
  }
  async say(to: string, text: string, isAction = false): Promise<void> {
    await this.ask(['say', to, text, String(isAction)], 'sent', to)
  }
  received(): string[] {
    return this.events
      .filter(([type]) => type === 'message')
      .map(([, channel, sender, action, text]) =>
        `${channel ? `${channel} ` : ''}${sender}: ${action === 'true' ? '/me ' : ''}${text}`
      )
  }
  async isReady(channel: string): Promise<boolean> {
    return (await this.ask(['status', channel], 'status', channel))[2] === 'ENCRYPTED'
  }
  async keys(name: string): Promise<[string | null, string | null]> {
    const [, , known, changed] = await this.ask(['keys', name], 'keys', name)
    return [known === 'null' ? null : known!, changed === 'null' ? null : changed!]
  }
  async accept(name: string, key: string): Promise<void> {
    await this.ask(['accept', name, key], 'accepted', 'true')
  }
  knows(name: string): boolean {
    return this.events.some(([type, , names]) => type === 'users' && names?.split(',').includes(name))
  }
  close(): void {
    this.child.stdin.end()
  }
}

class ElectronClient extends TestClient implements Client {
  name = ''

  static async start(
    port: number,
    name: string,
    createTransport?: () => ChatTransport,
    keyFolder?: string
  ): Promise<ElectronClient> {
    const client = new ElectronClient(createTransport, keyFolder ? new FileKeyStorage(keyFolder) : undefined)
    client.name = name
    await client.login(port, name)
    return client
  }

  join(channel: string): void {
    this.chat.joinChannel(channel)
  }
  part(channel: string): void {
    this.chat.partChannel(channel)
  }
  received(): string[] {
    return this.messages
  }
  isReady(channel: string): Promise<boolean> {
    return Promise.resolve(this.statusOf(channel) === 'encrypted')
  }
  keys(name: string): Promise<[string | null, string | null]> {
    const { known, changed } = this.chat.getUserKeys(name)
    return Promise.resolve([known, changed])
  }
  async accept(name: string, key: string): Promise<void> {
    if (!(await this.chat.acceptUserKey(name, key))) throw new Error('key not accepted')
  }
  knows(name: string): boolean {
    return this.users.has(name)
  }
  close(): void {
    this.chat.disconnect()
  }
}

async function check(name: string, action: () => Promise<void>): Promise<void> {
  try {
    await action()
    console.log(`PASS  ${name}`)
  } catch (err) {
    failures++
    console.log(`FAIL  ${name}: ${(err as Error).message}`)
  }
}

function assert(condition: boolean, message: string): void {
  if (!condition) throw new Error(message)
}

let messageCount = 0

/** Waits until every member can read the messages of every other one. */
async function allCanTalk(channel: string, members: Client[]): Promise<void> {
  for (const sender of members) {
    for (const receiver of members.filter((member) => member !== sender)) {
      const end = Date.now() + 15_000
      let arrived = false
      // Members of an encrypted group don't all get there at the same time
      while (!arrived) {
        if (Date.now() > end) throw new Error(`${receiver.name} can't read ${sender.name}`)
        const text = `message ${messageCount++}`
        await sender.say(channel, text)
        const expected = `${channel} ${sender.name}: ${text}`
        arrived = await until('', () => receiver.received().includes(expected), 300).then(
          () => true,
          () => false
        )
      }
    }
  }
}

async function joinAll(channel: string, members: Client[]): Promise<void> {
  for (const member of members) {
    member.join(channel)
    const end = Date.now() + 15_000
    while (!(await member.isReady(channel))) {
      if (Date.now() > end) throw new Error(`${member.name} isn't in the group of ${channel}`)
      await new Promise((r) => setTimeout(r, 20))
    }
  }
}

async function gets(client: Client, message: string): Promise<void> {
  await until(
    `${client.name} to get "${message.slice(0, 60)}", got ${JSON.stringify(client.received()).slice(-300)}`,
    () => client.received().includes(message),
    15_000
  )
}

async function direct(from: Client, to: Client, text: string): Promise<void> {
  await until(`${from.name} to know ${to.name}`, () => from.knows(to.name), 2000).catch(
    () => {}
  )
  await from.say(to.name, text)
  await gets(to, `${from.name}: ${text}`)
}

/** Checks that work the same over both servers. */
async function checkServer(
  label: string,
  port: number,
  clients: { java: () => Promise<JavaClient>[]; electron: () => Promise<ElectronClient>[] }
): Promise<void> {
  const java = await Promise.all(clients.java())
  const electron = await Promise.all(clients.electron())
  const [java1, java2] = java as [JavaClient, JavaClient]
  const electron1 = electron[0]!
  const all: Client[] = [...java, ...electron]

  await check(`${label}: everybody can talk in a channel created by Java`, async () => {
    await joinAll('#java', all)
    await allCanTalk('#java', all)
  })
  await check(`${label}: everybody can talk in a channel created by Electron`, async () => {
    const reversed = [...all].reverse()
    await joinAll('#electron', reversed)
    await allCanTalk('#electron', reversed)
  })
  await check(`${label}: special characters, actions and long messages arrive unchanged`, async () => {
    const long = '€'.repeat(MAX_MESSAGE_TEXT_LENGTH)
    for (const sender of [java1, electron1]) {
      await sender.say('#java', 'Grüße 👋 <b>&amp;</b>')
      await sender.say('#java', 'waves', true)
      await sender.say('#java', long)
      for (const receiver of all.filter((member) => member !== sender)) {
        await gets(receiver, `#java ${sender.name}: Grüße 👋 <b>&amp;</b>`)
        await gets(receiver, `#java ${sender.name}: /me waves`)
        await gets(receiver, `#java ${sender.name}: ${long}`)
      }
    }
  })
  await check(`${label}: direct messages both ways`, async () => {
    await direct(java1, electron1, 'from java')
    await direct(electron1, java1, 'answer from electron')
    await direct(electron1, java2, 'from electron')
    await direct(java2, electron1, 'answer from java')
  })
  await check(`${label}: both show the same keys`, async () => {
    const [javaKey] = await java1.keys(java1.name)
    const [electronKey] = await electron1.keys(electron1.name)
    assert(!!javaKey && javaKey === (await electron1.keys(java1.name))[0], 'Java key differs')
    assert(!!electronKey && electronKey === (await java1.keys(electron1.name))[0], 'Electron key differs')
  })
  await check(`${label}: a member that leaves is out, and can come back`, async () => {
    for (const leaver of [electron1, java2]) {
      const others = all.filter((member) => member !== leaver)
      leaver.part('#java')
      await allCanTalk('#java', others)
      const text = `without ${leaver.name}`
      await others[0]!.say('#java', text)
      await gets(others[1]!, `#java ${others[0]!.name}: ${text}`)
      await joinAll('#java', [leaver])
      await allCanTalk('#java', all)
      assert(!leaver.received().some((m) => m.endsWith(text)), 'read a message after leaving')
    }
  })
  await check(`${label}: changed keys block until they are accepted`, async () => {
    const second = await ElectronClient.start(port, 'changing')
    await direct(second, java1, 'first key')
    await direct(second, electron1, 'first key')
    second.close()

    await until('the disconnect', () => !electron1.users.has('changing'))
    const replaced = await JavaClient.login(port, 'changing')
    await until('the new connection', () => electron1.users.has('changing'))
    await replaced.event('users', '')
    for (const receiver of [java1, electron1]) {
      await replaced.say(receiver.name, 'not seen')
      await until(`a warning for ${receiver.name}`, () =>
        receiver === java1
          ? java1.events.some(([type, name]) => type === 'not-trusted' && name === 'changing')
          : electron1.encryption.usersWithChangedKeys.includes('changing')
      )
      const [known, changed] = await receiver.keys('changing')
      assert(known !== changed && changed === (await replaced.keys('changing'))[0], 'wrong key shown')
      await receiver.accept('changing', changed!)
      await direct(receiver, replaced, 'accepted')
      await direct(replaced, receiver, 'thanks')
      assert(!receiver.received().includes('changing: not seen'), 'got a blocked message')
    }
    replaced.close()
  })
  await check(`${label}: a channel goes on after members disconnect`, async () => {
    java1.close()
    const rest = all.filter((member) => member !== java1)
    await allCanTalk('#java', rest)
  })
  for (const client of all) client.close()
}

async function checkElectronServer(): Promise<void> {
  const server = new HostServer({ webRoot: workFolder })
  const { port } = await server.listen(0, '127.0.0.1')
  Object.assign(globalThis, { WebSocket, location: { protocol: 'http:' } })
  const browserClientPath = '../../src/web/wsClient'
  const { BrowserWsClient } = (await import(browserClientPath)) as { BrowserWsClient: new () => ChatTransport }

  await checkServer('Electron server', port, {
    java: () => [JavaClient.login(port, 'java-one'), JavaClient.login(port, 'jävä two')],
    electron: () => [
      ElectronClient.start(port, 'desktop ü'),
      ElectronClient.start(port, 'browser', () => new BrowserWsClient())
    ]
  })

  // The Java app can't change a name while connected
  await check('Electron server: Java clients follow when a client changes its name', async () => {
    const java = await JavaClient.login(port, 'java')
    const electron = await ElectronClient.start(port, 'electron')
    await joinAll('#names', [java, electron])
    await direct(java, electron, 'before')
    assert((await electron.setNickname('electron-new')).success, 'rename failed')
    electron.name = 'electron-new'
    await allCanTalk('#names', [java, electron])
    await direct(java, electron, 'after')
    await direct(electron, java, 'after')
    for (const client of [java, electron]) client.close()
  })

  await check('Electron server: both apps use the same key files', async () => {
    const other = await ElectronClient.start(port, 'other')
    for (const [name, javaFirst] of [['shared one', true], ['shared zwö', false]] as const) {
      const folder = join(workFolder, `shared-${javaFirst}`)
      const keys: (string | null)[][] = []
      for (const useJava of [javaFirst, !javaFirst, javaFirst]) {
        const client = useJava
          ? await JavaClient.login(port, name, folder)
          : await ElectronClient.start(port, name, undefined, folder)
        await until(`${name} to connect`, () => other.knows(name))
        await direct(client, other, `hello ${keys.length}`)
        await direct(other, client, `answer ${keys.length}`)
        keys.push([(await client.keys(name))[0], (await client.keys('other'))[0]])
        client.close()
        await until(`${name} to disconnect`, () => !other.knows(name))
      }
      assert(!!keys[0]![0] && !!keys[0]![1], 'no keys')
      assert(keys.every((k) => String(k) === String(keys[0])), 'the keys differ')
      // Another file or a repeated line would mean that one app didn't find the other's
      const files = readdirSync(folder)
      assert(files.length === 2, `unexpected files: ${files}`)
      const known = files.find((file) => file.startsWith('known-keys-'))!
      // The user's own key may be in there as well
      const lines = readFileSync(join(folder, known), 'utf8').trim().split('\n')
      assert(new Set(lines).size === lines.length, 'a known key was stored twice')
    }
    assert(other.encryption.usersWithChangedKeys.length === 0, 'got a warning about a changed key')
    other.close()
  })

  await check('Electron server: a Java client is told that it cannot join with a password set', async () => {
    server.core.setPassword('secret')
    const java = new JavaClient(port, 'no-password')
    await java.event('incompatible')
    java.close()
  })
  server.close()
}

async function checkJavaServer(): Promise<void> {
  const port = await freePort()
  const server = startJava('InteropServer', String(port))
  await new Promise<void>((resolveStart, reject) => {
    server.once('exit', () => reject(new Error('the Java server stopped')))
    createInterface({ input: server.stdout }).once('line', (line) =>
      line === 'listening' ? resolveStart() : reject(new Error(line))
    )
  })

  await checkServer('Java server', port, {
    java: () => [JavaClient.login(port, 'java-one'), JavaClient.login(port, 'jävä two')],
    electron: () => [ElectronClient.start(port, 'desktop ü'), ElectronClient.start(port, 'desktop two')]
  })

  await check('Java server: an Electron client can change its name, and a taken one is reported', async () => {
    const electron = await ElectronClient.start(port, 'electron')
    const other = await ElectronClient.start(port, 'taken')
    await joinAll('#names', [electron, other])
    const rejected = await electron.setNickname('taken')
    assert(!rejected.success && rejected.name === 'taken', 'taken name not reported')
    assert((await electron.setNickname('electron-new')).success, 'rename failed')
    electron.name = 'electron-new'
    await allCanTalk('#names', [electron, other])
    for (const client of [electron, other]) client.close()
  })

  await check('Java server: a password is ignored, and there are no topics', async () => {
    const electron = new ElectronClient()
    assert(await electron.connect(port, 'some password'), 'password not accepted')
    assert((await electron.setNickname('password')).success, 'name not accepted')
    electron.join('#topics')
    electron.chat.setChannelTopic('#topics', 'x')
    electron.chat.requestChannelList()
    await until('the channel list', () => electron.channels().length > 0)
    assert(electron.channels().every((c) => c.topic === '' && c.creatorId === ''), 'unexpected topic')
    electron.close()
  })
  server.stdin.end()
}

function freePort(): Promise<number> {
  return new Promise((resolvePort) => {
    const probe = net.createServer().listen(0, '127.0.0.1', () => {
      const { port } = probe.address() as net.AddressInfo
      probe.close(() => resolvePort(port))
    })
  })
}

async function main(): Promise<void> {
  if (!libraries) throw new Error("the path of the Java app's lib folder is missing, see the top of this file")
  if (!process.env['VERBOSE']) console.warn = () => {}
  execFileSync(
    'javac',
    ['-encoding', 'UTF-8', '-d', workFolder, '-cp', classPath]
      .concat(['InteropClient.java', 'InteropServer.java'].map((file) => join(__dirname, file))),
    { stdio: 'inherit' }
  )
  await Promise.all([checkElectronServer(), checkJavaServer()])
}

main()
  .catch((err) => {
    failures++
    console.error('FAILED:', err)
  })
  .finally(async () => {
    // Give them a moment to stop by themselves
    await new Promise((r) => setTimeout(r, 500))
    for (const child of processes) child.kill()
    await new Promise((r) => setTimeout(r, 500))
    rmSync(workFolder, { recursive: true, force: true })
    console.log(failures === 0 ? 'All passed' : `${failures} failed`)
    process.exit(failures === 0 ? 0 : 1)
  })
