import { beforeEach, describe, expect, it } from 'vitest'
import type { portochat } from '@proto/portochat'
import { COMMIT_TIMEOUT_MS, GroupManager, RETRY_ADD_MS } from './groupManager'
import { FakePeer } from './testHelpers'
import { UserRegistry, type UserRecord } from './userRegistry'

const bytes = (...values: number[]): Uint8Array => Uint8Array.from(values)

/** The server's side only: no real encryption, so any bytes will do. */
describe('GroupManager', () => {
  let users: UserRegistry
  let groups: GroupManager
  let tasks: { task: () => void; delayMs: number }[]
  let alice: UserRecord
  let bob: UserRecord
  let carol: UserRecord

  beforeEach(() => {
    users = new UserRegistry()
    tasks = []
    groups = new GroupManager((task, delayMs) => tasks.push({ task, delayMs }))
    alice = addUser('alice')
    bob = addUser('bob')
    carol = addUser('carol')
  })

  function addUser(name: string, packages = 10): UserRecord {
    const user = users.addConnection(new FakePeer(), '127.0.0.1')
    users.setName(user, name)
    if (packages > 0) {
      groups.addKeyPackages(user, Array.from({ length: packages }, (_, i) => bytes(i + 1)))
    }
    return user
  }

  const take = (user: UserRecord): portochat.IPortoChatMessage[] => (user.peer as FakePeer).take()

  function runTasks(delayMs: number): void {
    const due = tasks.filter((t) => t.delayMs === delayMs)
    tasks = tasks.filter((t) => t.delayMs !== delayMs)
    for (const { task } of due) task()
  }

  /** Answers the last membership request a user got. */
  function commit(user: UserRecord, overrides: portochat.IGroupCommit = {}): portochat.IPortoChatMessage[] {
    const request = take(user).reverse().find((m) => m.membershipRequest)?.membershipRequest
    expect(request).toBeTruthy()
    groups.handleCommit(user, {
      groupId: request!.groupId,
      requestId: request!.requestId,
      epoch: epochs.get(String(request!.groupId)) ?? 0,
      commit: bytes(1),
      welcome: request!.add ? bytes(2) : undefined,
      ...overrides
    })
    const result = take(user)
    if (result.some((m) => m.commitResult?.accepted)) {
      epochs.set(String(request!.groupId), (epochs.get(String(request!.groupId)) ?? 0) + 1)
    }
    return result
  }
  const epochs = new Map<string, number>()

  /** Puts users into the group of a channel. Alice is first, and adds the others. */
  function fillChannel(...members: UserRecord[]): Uint8Array {
    groups.channelJoined('#c', alice)
    const groupId = take(alice).find((m) => m.createGroup)!.createGroup!.groupId!
    for (const member of members) {
      groups.channelJoined('#c', member)
      commit(alice)
    }
    for (const member of [alice, ...members]) take(member)
    return groupId
  }

  it('lets the first user create the group and add the next one', () => {
    groups.channelJoined('#c', alice)
    const created = take(alice)
    expect(created[0]?.createGroup?.target).toEqual({ channel: '#c' })

    groups.channelJoined('#c', bob)
    const result = commit(alice)
    expect(result[0]?.commitResult?.accepted).toBe(true)
    expect(take(bob)).toEqual([
      {
        groupWelcome: {
          groupId: created[0]!.createGroup!.groupId,
          target: { channel: '#c' },
          welcome: bytes(2)
        }
      }
    ])
  })

  it('sends commits to the other members, and not to the one that is removed', () => {
    fillChannel(bob, carol)
    groups.channelParted('#c', bob)
    commit(alice)
    expect(take(bob)).toEqual([])
    expect(take(carol)[0]?.groupCommit?.commit).toEqual(bytes(1))
  })

  it('makes one change at a time', () => {
    groups.channelJoined('#c', alice)
    groups.channelJoined('#c', bob)
    groups.channelJoined('#c', carol)
    expect(take(alice).filter((m) => m.membershipRequest)).toHaveLength(1)
  })

  it('refuses commits that do not answer the current request', () => {
    groups.channelJoined('#c', alice)
    groups.channelJoined('#c', bob)
    const request = take(alice).find((m) => m.membershipRequest)!.membershipRequest!
    const good = {
      groupId: request.groupId,
      requestId: request.requestId,
      epoch: 0,
      commit: bytes(1),
      welcome: bytes(2)
    }
    const bad: [UserRecord, portochat.IGroupCommit][] = [
      [bob, good],
      [alice, { ...good, requestId: 999 }],
      [alice, { ...good, epoch: 1 }],
      [alice, { ...good, welcome: undefined }],
      [alice, { ...good, commit: undefined }],
      [alice, { ...good, groupId: bytes(9) }]
    ]
    for (const [user, attempt] of bad) {
      groups.handleCommit(user, attempt)
      expect(take(user)[0]?.commitResult?.accepted).toBe(false)
    }
    groups.handleCommit(alice, good)
    expect(take(alice)[0]?.commitResult?.accepted).toBe(true)
    groups.handleCommit(alice, good) // only once
    expect(take(alice)[0]?.commitResult?.accepted).toBe(false)
  })

  it('asks another member after a timeout, and tries an add again later if nobody does it', () => {
    fillChannel(bob)
    groups.channelJoined('#c', carol)
    expect(take(alice)[0]?.membershipRequest?.add?.userName).toBe('carol')
    runTasks(COMMIT_TIMEOUT_MS)
    expect(take(bob)[0]?.membershipRequest?.add?.userName).toBe('carol')
    runTasks(COMMIT_TIMEOUT_MS)
    expect([...take(alice), ...take(bob)]).toEqual([])
    runTasks(RETRY_ADD_MS)
    expect(take(alice)[0]?.membershipRequest?.add?.userName).toBe('carol')
  })

  it('starts a new group if nobody removes a user', () => {
    const old = fillChannel(bob, carol)
    groups.channelParted('#c', carol)
    runTasks(COMMIT_TIMEOUT_MS)
    runTasks(COMMIT_TIMEOUT_MS)
    const messages = [...take(alice), ...take(bob)]
    const created = messages.find((m) => m.createGroup)!.createGroup!
    expect(created.groupId).not.toEqual(old)
    expect(take(carol)).toEqual([])
  })

  it('adds a user again that left and came back before anybody removed it', () => {
    fillChannel(bob)
    groups.channelParted('#c', bob)
    groups.channelJoined('#c', bob)
    expect(commit(alice)[0]?.commitResult?.accepted).toBe(true)
    expect(take(bob)).toEqual([])
  })

  it('relays messages with its own idea of sender and destination', () => {
    const groupId = fillChannel(bob)
    const sent = groups.relayChat(alice, {
      groupId,
      senderId: carol.id,
      destinationId: '#other',
      isChannel: false,
      encryptedContent: bytes(7)
    })
    expect(sent).toBe(true)
    expect(take(bob)).toEqual([
      {
        chatMessage: {
          senderId: alice.id,
          destinationId: '#c',
          isChannel: true,
          groupId,
          encryptedContent: bytes(7)
        }
      }
    ])
    expect(take(alice)).toEqual([])
  })

  it('does not relay messages of users that are not in the group, or left it', () => {
    const groupId = fillChannel(bob)
    expect(groups.relayChat(carol, { groupId })).toBe(false)
    groups.channelParted('#c', bob)
    expect(groups.relayChat(bob, { groupId })).toBe(false)
    groups.relayChat(alice, { groupId })
    expect(take(bob)).toEqual([])
  })

  it('opens a direct conversation once, and ends it when one user is gone', () => {
    groups.openDirectGroup(alice, bob)
    groups.openDirectGroup(bob, alice)
    const created = take(alice)[0]!.createGroup!
    expect(created.target).toEqual({ userId: bob.id })
    groups.userDisconnected(bob)
    expect(groups.relayChat(alice, { groupId: created.groupId })).toBe(false)
  })

  it('adds a renamed user under the new name, once it has new key packages', () => {
    fillChannel(bob)
    users.setName(bob, 'robert')
    groups.userRenamed(bob)
    const removal = (alice.peer as FakePeer).sent.find((m) => m.membershipRequest)
    expect(removal?.membershipRequest?.remove?.userName).toBe('bob')
    commit(alice)
    groups.addKeyPackages(bob, [bytes(50)])
    expect(take(alice)[0]?.membershipRequest?.add).toEqual({
      userName: 'robert',
      keyPackage: bytes(50)
    })
  })

  it('removes and adds a member that lost the group', () => {
    const groupId = fillChannel(bob)
    groups.rejoin(bob, groupId)
    expect((alice.peer as FakePeer).sent[0]?.membershipRequest?.remove?.userName).toBe('bob')
    commit(alice)
    expect(take(bob)).toEqual([])
  })

  it('asks for more key packages when few are left, and ignores unusable ones', () => {
    const dave = addUser('dave', 0)
    groups.addKeyPackages(dave, [bytes(), new Uint8Array(5000), bytes(1), bytes(2)])
    groups.channelJoined('#c', alice)
    groups.channelJoined('#c', dave)
    expect(take(dave)).toEqual([{ keyPackageRequest: { count: 9 } }])
  })

  it('leaves out users without key packages', () => {
    const dave = addUser('dave', 0)
    groups.channelJoined('#c', dave)
    expect(take(dave)).toEqual([])
    groups.channelJoined('#c', alice)
    expect(take(alice)[0]?.createGroup).toBeTruthy()
  })
})
