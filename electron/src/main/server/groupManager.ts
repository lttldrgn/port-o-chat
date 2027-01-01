import { randomUUID } from 'node:crypto'
import { portochat } from '@proto/portochat'
import type { UserRecord } from './userRegistry'

/** How long a member gets to make a commit before another one is asked. */
export const COMMIT_TIMEOUT_MS = 5_000
/** When to try again to add a user that no member would add. */
export const RETRY_ADD_MS = 60_000
/** Number of key packages to ask a client for. */
const KEY_PACKAGE_TARGET = 10
/** Ask for more key packages when fewer than this are left. */
const KEY_PACKAGE_MINIMUM = 3
const MAX_KEY_PACKAGES = 100
const MAX_KEY_PACKAGE_LENGTH = 4096

/** Runs a task after a delay. */
export type Scheduler = (task: () => void, delayMs: number) => void

/** The key packages of a user, each of which can add the user to one group. */
interface KeyPackages {
  unused: Uint8Array[]
  requested: boolean
}

/** A user that is in the MLS group. */
interface Member {
  /** The name the user was added with. */
  readonly name: string
  /** True if the client no longer has the group's keys. */
  lost: boolean
}

/** A membership change a member was asked to make. */
interface Change {
  requestId: number
  readonly subject: UserRecord
  readonly subjectName: string
  /** Null to remove the subject. */
  readonly keyPackage: Uint8Array | null
  committer: UserRecord | null
  readonly failedCommitters: Set<UserRecord>
}

/** The group of a channel or a direct conversation. */
class EncryptedGroup {
  /** The users that should be in the group. */
  readonly users = new Set<UserRecord>()
  /** The users that are in the group, longest member first. */
  readonly members = new Map<UserRecord, Member>()
  /** Users that no member would add. */
  readonly blocked = new Set<UserRecord>()
  /** Null while there is nobody to create it. */
  id: Buffer | null = null
  epoch = 0
  change: Change | null = null

  /** @param channel Name of the channel, null for a direct conversation */
  constructor(readonly channel: string | null) {}

  /** Checks whether a member belongs in the group and can still use it. */
  isActive(user: UserRecord | null): user is UserRecord {
    const member = user ? this.members.get(user) : undefined
    return !!user && !!member && !member.lost && this.users.has(user) && member.name === user.name
  }

  /** Describes what the group is for, as one of its users sees it. */
  targetFor(receiver: UserRecord): portochat.IGroupTarget {
    return this.channel !== null
      ? { channel: this.channel }
      : { userId: this.otherUser(receiver).id }
  }

  /** Finds the other user of a direct conversation. */
  otherUser(user: UserRecord): UserRecord {
    return [...this.users].find((candidate) => candidate !== user) ?? user
  }
}

/**
 * Port of the Java app's GroupManager. Keeps the end-to-end encrypted groups in
 * line with who is in each channel or direct conversation. The server can't
 * change a group itself, so it asks a member to do it, one change at a time. It
 * only passes on the encrypted data and can't read any of it.
 *
 * Every member has to get commits and chat messages in the same order. That
 * holds because nothing in here is asynchronous.
 */
export class GroupManager {
  private readonly channelGroups = new Map<string, EncryptedGroup>()
  /** Direct conversations by the ids of the two users in them. */
  private readonly directGroups = new Map<string, EncryptedGroup>()
  /** Only has users that uploaded key packages, so only those take part in groups. */
  private readonly keyPackages = new Map<UserRecord, KeyPackages>()
  private nextRequestId = 1

  constructor(private readonly schedule: Scheduler) {}

  /** Stores key packages for adding the user to groups. */
  addKeyPackages(user: UserRecord, uploaded: Uint8Array[]): void {
    const stored = this.keyPackages.get(user) ?? { unused: [], requested: false }
    this.keyPackages.set(user, stored)
    stored.requested = false
    for (const keyPackage of uploaded) {
      if (
        stored.unused.length < MAX_KEY_PACKAGES &&
        keyPackage.length > 0 &&
        keyPackage.length <= MAX_KEY_PACKAGE_LENGTH
      ) {
        stored.unused.push(keyPackage)
      }
    }
    for (const group of this.groupsOf(user)) {
      group.blocked.delete(user)
      this.update(group)
    }
  }

  /** Call after a user joined a channel. */
  channelJoined(channel: string, user: UserRecord): void {
    const group = this.channelGroups.get(channel) ?? new EncryptedGroup(channel)
    this.channelGroups.set(channel, group)
    group.users.add(user)
    this.update(group)
  }

  /** Call after a user left a channel. */
  channelParted(channel: string, user: UserRecord): void {
    const group = this.channelGroups.get(channel)
    if (group) this.removeUser(group, user)
  }

  /** Starts an encrypted conversation between two users, unless there is one. */
  openDirectGroup(user: UserRecord, other: UserRecord): void {
    const key = directKey([user, other])
    if (user !== other && !this.directGroups.has(key)) {
      const group = new EncryptedGroup(null)
      group.users.add(user).add(other)
      this.directGroups.set(key, group)
      this.update(group)
    }
  }

  /**
   * Call after a user changed its name. Members are identified by name, so the
   * user is added to its channels again under the new one.
   *
   * Direct conversations end, because the other users are told that the user
   * disconnected and came back (see ChatRouter).
   */
  userRenamed(user: UserRecord): void {
    // They were made for the old name
    this.keyPackages.delete(user)
    for (const group of this.groupsOf(user)) {
      const member = group.members.get(user)
      if (group.channel === null) {
        this.endDirectGroup(group)
      } else {
        if (member) member.lost = true
        this.update(group)
      }
    }
  }

  /** Call after a user disconnected. */
  userDisconnected(user: UserRecord): void {
    this.keyPackages.delete(user)
    for (const group of this.groupsOf(user)) {
      if (group.channel === null) this.endDirectGroup(group)
      else this.removeUser(group, user)
    }
  }

  /** Handles a client that can't follow a group any more. */
  rejoin(user: UserRecord, groupId: Uint8Array): void {
    const group = this.findGroup(groupId)
    const member = group?.members.get(user)
    if (group && member) {
      member.lost = true
      group.blocked.delete(user)
      this.update(group)
    }
  }

  /**
   * Handles the commit a member made for a membership request. The first
   * commit that answers the current request is accepted, any other isn't.
   */
  handleCommit(user: UserRecord, commit: portochat.IGroupCommit): void {
    const group = this.findGroup(commit.groupId)
    const change = group?.change
    const hasWelcome = !!commit.welcome?.length
    const accepted =
      !!group &&
      !!change &&
      change.requestId === Number(commit.requestId ?? 0) &&
      change.committer === user &&
      group.epoch === Number(commit.epoch ?? 0) &&
      !!commit.commit?.length &&
      hasWelcome === (change.keyPackage !== null)
    user.peer.send({
      commitResult: {
        groupId: commit.groupId,
        epoch: commit.epoch,
        accepted,
        requestId: commit.requestId
      }
    })
    if (accepted) this.applyChange(group, change, commit)
  }

  /**
   * Passes an encrypted message on to the other members of its group.
   *
   * @returns False if the user isn't in the group
   */
  relayChat(user: UserRecord, message: portochat.IChatMessage): boolean {
    const group = this.findGroup(message.groupId)
    const allowed = !!group && group.isActive(user)
    if (allowed) {
      // Fill in the rest ourselves rather than trusting the client
      this.sendToOthers(group, user, {
        chatMessage: {
          senderId: user.id,
          destinationId: group.channel ?? group.otherUser(user).id,
          isChannel: group.channel !== null,
          groupId: group.id,
          encryptedContent: message.encryptedContent
        }
      })
    }
    return allowed
  }

  /** Applies an accepted commit, and passes it on to the other members. */
  private applyChange(group: EncryptedGroup, change: Change, commit: portochat.IGroupCommit): void {
    group.change = null
    // A removed user must not get the commit, or anything after it
    if (change.keyPackage === null) group.members.delete(change.subject)
    if (change.committer) {
      this.sendToOthers(group, change.committer, {
        groupCommit: { groupId: group.id, epoch: group.epoch, commit: commit.commit }
      })
    }
    if (change.keyPackage !== null) {
      group.members.set(change.subject, { name: change.subjectName, lost: false })
      change.subject.peer.send({
        groupWelcome: {
          groupId: group.id,
          target: group.targetFor(change.subject),
          welcome: commit.welcome
        }
      })
    }
    group.epoch++
    // There may now be a member that is willing to add them
    group.blocked.clear()
    this.update(group)
  }

  /** Takes a user out of a channel group. */
  private removeUser(group: EncryptedGroup, user: UserRecord): void {
    group.users.delete(user)
    group.blocked.delete(user)
    const member = group.members.get(user)
    // If the user comes back it needs to be added again, even if nobody has
    // removed it by then
    if (member) member.lost = true
    this.update(group)
  }

  private endDirectGroup(group: EncryptedGroup): void {
    this.directGroups.delete(directKey([...group.users]))
    group.users.clear()
    group.change = null
  }

  /**
   * Starts the next step that brings the members of the group in line with the
   * users that should be in it. Call this after every change to either.
   */
  private update(group: EncryptedGroup): void {
    if (group.users.size === 0) {
      group.change = null
      if (group.channel !== null && this.channelGroups.get(group.channel) === group) {
        this.channelGroups.delete(group.channel)
      }
    } else {
      this.checkCurrentChange(group)
      if (!group.change) {
        if (![...group.members.keys()].some((user) => group.isActive(user))) {
          this.createGroup(group, new Set())
        }
        if (group.id) this.startNextChange(group)
      }
    }
  }

  /**
   * Drops the current change if it is no longer wanted, or asks another member
   * if the one that was asked can't do it any more.
   */
  private checkCurrentChange(group: EncryptedGroup): void {
    const change = group.change
    if (change) {
      const currentName = group.users.has(change.subject) ? change.subject.name : null
      if (change.keyPackage !== null && change.subjectName !== currentName) {
        group.change = null
      } else if (!group.isActive(change.committer)) {
        this.askNextCommitter(group, change)
      }
    }
  }

  /**
   * Starts over with a new group that only has its creator in it.
   *
   * @param avoid Users that should only create it if nobody else can
   */
  private createGroup(group: EncryptedGroup, avoid: Set<UserRecord>): void {
    group.id = null
    group.epoch = 0
    group.change = null
    group.members.clear()
    group.blocked.clear()

    const candidates = [...group.users].filter((user) => this.keyPackages.has(user))
    const creator = candidates.find((user) => !avoid.has(user)) ?? candidates[0]
    if (creator) {
      // Random, so it can't be confused with an earlier group
      group.id = Buffer.from(randomUUID())
      group.members.set(creator, { name: creator.name ?? '', lost: false })
      creator.peer.send({
        createGroup: { groupId: group.id, target: group.targetFor(creator) }
      })
    }
  }

  /** Starts the next change that is needed, if there is one. */
  private startNextChange(group: EncryptedGroup): void {
    // Remove users first, so they can't read any more messages
    let change: Change | null = null
    for (const [user, member] of group.members) {
      if (!change && !group.isActive(user)) change = newChange(user, member.name, null)
    }
    for (const user of group.users) {
      if (!change && !group.members.has(user) && !group.blocked.has(user)) {
        const keyPackage = this.takeKeyPackage(user)
        if (keyPackage) change = newChange(user, user.name ?? '', keyPackage)
      }
    }
    if (change) {
      group.change = change
      this.askNextCommitter(group, change)
    }
  }

  /** Asks a member that hasn't failed yet to make the current change. */
  private askNextCommitter(group: EncryptedGroup, change: Change): void {
    change.committer =
      [...group.members.keys()].find(
        (user) => group.isActive(user) && !change.failedCommitters.has(user)
      ) ?? null

    if (change.committer) {
      const requestId = this.nextRequestId++
      change.requestId = requestId
      change.committer.peer.send({
        membershipRequest: {
          groupId: group.id,
          requestId,
          add: change.keyPackage
            ? { userName: change.subjectName, keyPackage: change.keyPackage }
            : undefined,
          remove: change.keyPackage ? undefined : { userName: change.subjectName }
        }
      })
      this.schedule(() => this.commitTimedOut(group, requestId), COMMIT_TIMEOUT_MS)
    } else if (change.keyPackage !== null) {
      group.change = null
      this.block(group, change.subject)
      this.update(group)
    } else {
      // The user must not stay in the group, so continue without it in a new one
      this.createGroup(group, change.failedCommitters)
      this.update(group)
    }
  }

  /** Stops trying to add a user for a while. */
  private block(group: EncryptedGroup, user: UserRecord): void {
    group.blocked.add(user)
    this.schedule(() => {
      if (group.blocked.delete(user)) this.update(group)
    }, RETRY_ADD_MS)
  }

  /** Asks another member if a change wasn't made in time. */
  private commitTimedOut(group: EncryptedGroup, requestId: number): void {
    const change = group.change
    if (change && change.requestId === requestId) {
      if (change.committer) change.failedCommitters.add(change.committer)
      this.askNextCommitter(group, change)
    }
  }

  /** Takes an unused key package, and asks the client for more if there are only a few left. */
  private takeKeyPackage(user: UserRecord): Uint8Array | null {
    const stored = this.keyPackages.get(user)
    const keyPackage = stored?.unused.shift() ?? null
    if (stored && stored.unused.length < KEY_PACKAGE_MINIMUM && !stored.requested) {
      stored.requested = true
      user.peer.send({ keyPackageRequest: { count: KEY_PACKAGE_TARGET - stored.unused.length } })
    }
    return keyPackage
  }

  /** Sends a message to all active members except one. */
  private sendToOthers(
    group: EncryptedGroup,
    user: UserRecord,
    message: portochat.IPortoChatMessage
  ): void {
    for (const member of group.members.keys()) {
      if (member !== user && group.isActive(member)) member.peer.send(message)
    }
  }

  /** Finds the groups a user should be in. */
  private groupsOf(user: UserRecord): EncryptedGroup[] {
    return this.allGroups().filter((group) => group.users.has(user))
  }

  /** Finds a group by its id, if it wasn't replaced. */
  private findGroup(groupId: Uint8Array | null | undefined): EncryptedGroup | undefined {
    return this.allGroups().find((group) => !!group.id && !!groupId && group.id.equals(groupId))
  }

  private allGroups(): EncryptedGroup[] {
    return [...this.channelGroups.values(), ...this.directGroups.values()]
  }
}

function newChange(subject: UserRecord, subjectName: string, keyPackage: Uint8Array | null): Change {
  return {
    requestId: 0,
    subject,
    subjectName,
    keyPackage,
    committer: null,
    failedCommitters: new Set()
  }
}

function directKey(users: UserRecord[]): string {
  return users
    .map((user) => user.id)
    .sort()
    .join()
}
