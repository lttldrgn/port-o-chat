import { beforeEach, describe, expect, it, vi } from 'vitest'
import { loadOrCreateIdentity, MemoryKeyStorage, type MlsMember } from './identity'
import { MlsManager } from './mlsManager'

const GROUP = new TextEncoder().encode('group')
const text = (s: string): Uint8Array => new TextEncoder().encode(s)

class Client {
  now = 1_000_000
  readonly distrusted = new Set<string>()
  readonly asked: string[] = []
  readonly mls: MlsManager
  readonly identity

  constructor(readonly name: string) {
    this.identity = loadOrCreateIdentity(new MemoryKeyStorage(), name)
    this.mls = new MlsManager(
      this.identity,
      (member: MlsMember) => {
        this.asked.push(member.username)
        return !this.distrusted.has(member.username)
      },
      () => this.now
    )
  }

  async encrypt(message: string): Promise<Uint8Array> {
    return (await this.mls.encrypt(GROUP, text(message)))!
  }

  async decrypt(data: Uint8Array): Promise<string | null> {
    const result = await this.mls.decrypt(GROUP, data)
    return result ? `${result.sender.username}: ${new TextDecoder().decode(result.content)}` : null
  }

  names(): string[] {
    return this.mls.getMembers(GROUP).map((member) => member.username)
  }
}

/** Adds a client to the group. */
async function add(committer: Client, joiner: Client, others: Client[] = []): Promise<void> {
  const change = await committer.mls.addMember(GROUP, joiner.name, await joiner.mls.createKeyPackage())
  for (const other of others) expect(await other.mls.processCommit(GROUP, change!.commit)).toBe(true)
  expect(committer.mls.commitAccepted(GROUP)).toBe(true)
  expect(await joiner.mls.joinGroup(change!.welcome!)).toEqual(GROUP)
}

describe('MlsManager', () => {
  let alice: Client
  let bob: Client
  let carol: Client

  beforeEach(async () => {
    vi.spyOn(console, 'warn').mockImplementation(() => {})
    alice = new Client('alice')
    bob = new Client('bob')
    carol = new Client('carol')
    expect(await alice.mls.createGroup(GROUP)).toBe(true)
    await add(alice, bob)
  })

  it('exchanges messages in a group of three', async () => {
    await add(bob, carol, [alice])
    for (const sender of [alice, bob, carol]) {
      const message = await sender.encrypt('hello ü')
      for (const receiver of [alice, bob, carol]) {
        if (receiver !== sender) expect(await receiver.decrypt(message)).toBe(`${sender.name}: hello ü`)
      }
    }
    expect(carol.names()).toEqual(['alice', 'bob', 'carol'])
  })

  it('reads a message only once, also after a commit', async () => {
    const message = await bob.encrypt('once')
    const change = await alice.mls.addMember(GROUP, 'carol', await carol.mls.createKeyPackage())
    expect(change).not.toBeNull()
    // Arrives while the commit is pending
    expect(await alice.decrypt(message)).toBe('bob: once')
    expect(await alice.decrypt(message)).toBeNull()
    alice.mls.commitAccepted(GROUP)
    expect(await alice.decrypt(message)).toBeNull()
  })

  it('keeps a removed member out', async () => {
    await add(alice, carol, [bob])
    const change = await alice.mls.removeMember(GROUP, 'bob')
    expect(change?.welcome).toBeNull()
    expect(await carol.mls.processCommit(GROUP, change!.commit)).toBe(true)
    alice.mls.commitAccepted(GROUP)
    expect(await bob.decrypt(await alice.encrypt('secret'))).toBeNull()
    expect(await carol.decrypt(await alice.encrypt('hi'))).toBe('alice: hi')
    expect(await bob.mls.processCommit(GROUP, change!.commit)).toBe(false)
  })

  it('works on after a rejected commit', async () => {
    const first = await alice.mls.addMember(GROUP, 'carol', await carol.mls.createKeyPackage())
    expect(first).not.toBeNull()
    expect(await alice.mls.removeMember(GROUP, 'bob')).toBeNull() // one at a time
    alice.mls.commitRejected(GROUP)
    expect(await bob.decrypt(await alice.encrypt('still here'))).toBe('alice: still here')
    await add(alice, carol, [bob])
    expect(await carol.decrypt(await bob.encrypt('welcome'))).toBe('bob: welcome')
  })

  it('applies the commit of another member while its own is pending', async () => {
    await alice.mls.addMember(GROUP, 'carol', await carol.mls.createKeyPackage())
    const change = await bob.mls.addMember(GROUP, 'carol', await carol.mls.createKeyPackage())
    expect(await alice.mls.processCommit(GROUP, change!.commit)).toBe(true)
    expect(alice.mls.commitAccepted(GROUP)).toBe(false)
    bob.mls.commitAccepted(GROUP)
    expect(await bob.decrypt(await alice.encrypt('ok'))).toBe('alice: ok')
  })

  it('reads messages from before a change for a minute', async () => {
    const early = await bob.encrypt('early')
    const late = await bob.encrypt('late')
    await add(alice, carol, [bob])
    alice.now += 59_000
    expect(await alice.decrypt(early)).toBe('bob: early')
    alice.now += 2_000
    expect(await alice.decrypt(late)).toBeNull()
  })

  it('does not join a group with somebody untrusted', async () => {
    carol.distrusted.add('bob')
    const change = await alice.mls.addMember(GROUP, 'carol', await carol.mls.createKeyPackage())
    expect(await carol.mls.joinGroup(change!.welcome!)).toBeNull()
    expect(carol.mls.isInGroup(GROUP)).toBe(false)
  })

  it('does not add or accept somebody untrusted, and stays usable', async () => {
    alice.distrusted.add('carol')
    expect(await alice.mls.addMember(GROUP, 'carol', await carol.mls.createKeyPackage())).toBeNull()
    const change = await bob.mls.addMember(GROUP, 'carol', await carol.mls.createKeyPackage())
    expect(await alice.mls.processCommit(GROUP, change!.commit)).toBe(false)
    expect(await bob.decrypt(await alice.encrypt('fine'))).toBe('alice: fine')
  })

  it('refuses a key package for another name than announced', async () => {
    expect(await alice.mls.addMember(GROUP, 'dave', await carol.mls.createKeyPackage())).toBeNull()
  })

  it('refuses a second member with the same name, without asking about its key', async () => {
    const impostor = new Client('bob')
    alice.asked.length = 0
    expect(await alice.mls.addMember(GROUP, 'bob', await impostor.mls.createKeyPackage())).toBeNull()
    expect(alice.asked).toEqual([])
  })

  it('uses a key package only once', async () => {
    const change = await alice.mls.addMember(GROUP, 'carol', await carol.mls.createKeyPackage())
    expect(await carol.mls.joinGroup(change!.welcome!)).toEqual(GROUP)
    carol.mls.leaveGroup(GROUP)
    expect(await carol.mls.joinGroup(change!.welcome!)).toBeNull()
  })

  it('refuses garbage, changed data and the wrong kind of message', async () => {
    const message = await bob.encrypt('x')
    const changed = message.slice()
    changed[changed.length - 1]! ^= 1
    expect(await alice.decrypt(changed)).toBeNull()
    expect(await alice.decrypt(new Uint8Array())).toBeNull()
    expect(await alice.decrypt(text('garbage'))).toBeNull()
    expect(await alice.mls.processCommit(GROUP, message)).toBe(false)
    expect(await alice.mls.joinGroup(message)).toBeNull()
    expect(await alice.mls.addMember(GROUP, 'bob', message)).toBeNull()
    expect(await alice.decrypt(message)).toBe('bob: x')
  })

  it('refuses names that are not valid UTF-8', async () => {
    const strange = new Client('\ud800') // can't be encoded, so it turns into another name
    expect(await alice.mls.addMember(GROUP, '\ud800', await strange.mls.createKeyPackage())).toBeNull()
  })
})
