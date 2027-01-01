import { bytesToHex, hexToBytes } from '@noble/hashes/utils.js'
import {
  contentTypes,
  createApplicationMessage,
  createCommit,
  createGroup,
  decode,
  defaultCredentialTypes,
  defaultKeyPackageEqualityConfig,
  defaultPaddingConfig,
  defaultProposalTypes,
  encode,
  generateKeyPackageWithKey,
  joinGroup,
  makeKeyPackageRef,
  mlsMessageDecoder,
  mlsMessageEncoder,
  nodeTypes,
  processKeyPackage,
  processMessage,
  protocolVersions,
  wireformats,
  zeroOutUint8Array,
  type ClientState,
  type CreateCommitResult,
  type KeyPackage,
  type LeafNode,
  type MlsContext,
  type MlsMessage,
  type MlsPrivateMessage,
  type PrivateKeyPackage,
  type Proposal,
  type RatchetTree
} from 'ts-mls'
import { cipherSuite } from './cipherSuite'
import type { MlsIdentity, MlsMember } from './identity'

/** How long messages from before a membership change can still be read. */
const OLD_EPOCH_LIFETIME_MS = 60_000
const MAX_OLD_EPOCHS = 5
const MAX_UINT64 = 2n ** 64n - 1n

export interface MembershipChange {
  commit: Uint8Array
  /** Null if the change removes a member. */
  welcome: Uint8Array | null
}

export interface DecryptedMessage {
  sender: MlsMember
  content: Uint8Array
}

interface OwnKeyPackage {
  publicPackage: KeyPackage
  privatePackage: PrivateKeyPackage
}

interface GroupState {
  current: ClientState
  /** Result of our own commit that the server hasn't confirmed yet. */
  pending: CreateCommitResult | null
  /** When each old epoch was replaced. */
  replacedAt: Map<bigint, number>
}

/** Members by their leaf index. Null for a leaf without a valid name. */
type Members = Map<number, MlsMember | null>

const context: MlsContext = {
  cipherSuite,
  authService: {
    // MlsManager.areMembersValid decides who is trusted, once it is known
    // that the signatures are right
    validateCredentialBatch: async () => ({ kind: 'ok' }),
    batchSize: 64
  },
  clientConfig: {
    keyRetentionConfig: {
      retainKeysForGenerations: 10,
      retainKeysForEpochs: MAX_OLD_EPOCHS,
      maximumForwardRatchetSteps: 200
    },
    // The Java app's key packages never expire, which ts-mls refuses by default
    lifetimeConfig: { maximumTotalLifetime: MAX_UINT64, validateLifetimeOnReceive: false },
    keyPackageEqualityConfig: defaultKeyPackageEqualityConfig,
    paddingConfig: defaultPaddingConfig
  }
}

/**
 * Port of the Java app's MlsManager: the MLS groups (RFC 9420) this client is
 * in. It knows nothing about channels or the server.
 *
 * Methods return null or false for anything that is wrong with data from
 * outside. Calls must not overlap, which EncryptedChat takes care of.
 */
export class MlsManager {
  private readonly groups = new Map<string, GroupState>()
  private unusedKeyPackages: OwnKeyPackage[] = []

  /**
   * @param isTrusted Decides whether the key belongs to the user. May remember what it is asked.
   */
  constructor(
    private readonly identity: MlsIdentity,
    private readonly isTrusted: (member: MlsMember) => boolean,
    private readonly now: () => number = Date.now
  ) {}

  /** Creates a single-use key package that others can add this client to a group with. */
  async createKeyPackage(): Promise<Uint8Array> {
    const own = await this.generateKeyPackage()
    this.unusedKeyPackages.push(own)
    return encode(mlsMessageEncoder, {
      version: protocolVersions.mls10,
      wireformat: wireformats.mls_key_package,
      keyPackage: own.publicPackage
    })
  }

  /** Creates a group with only this client in it. */
  async createGroup(groupId: Uint8Array): Promise<boolean> {
    let created = false
    if (!this.isInGroup(groupId)) {
      const own = await this.generateKeyPackage()
      const state = await createGroup({
        context,
        groupId: groupId.slice(),
        keyPackage: own.publicPackage,
        privateKeyPackage: own.privatePackage
      })
      this.groups.set(bytesToHex(groupId), newGroupState(state))
      created = true
    }
    return created
  }

  /** Joins the group of a welcome. Returns its id, or null if it can't be joined. */
  async joinGroup(welcomeMessage: Uint8Array): Promise<Uint8Array | null> {
    return this.attempt('join a group', async () => {
      const message = decodeMessage(welcomeMessage)
      if (message?.wireformat !== wireformats.mls_welcome) return null
      const receivers = new Set(message.welcome.secrets.map((s) => bytesToHex(s.newMember)))
      const own = await this.takeKeyPackage(receivers)
      if (!own) return null

      const state = await joinGroup({
        context,
        welcome: message.welcome,
        keyPackage: own.publicPackage,
        privateKeys: own.privatePackage
      })
      const groupId = state.groupContext.groupId
      if (this.isInGroup(groupId) || !this.areMembersValid(membersOf(state.ratchetTree), [])) {
        return null
      }
      this.groups.set(bytesToHex(groupId), newGroupState(state))
      return groupId
    })
  }

  /**
   * Makes a commit that adds a user. It only takes effect with commitAccepted.
   *
   * @param username The name the key package has to be for
   */
  async addMember(
    groupId: Uint8Array,
    username: string,
    keyPackageMessage: Uint8Array
  ): Promise<MembershipChange | null> {
    return this.attempt('add a member', async () => {
      const group = this.groups.get(bytesToHex(groupId))
      const message = decodeMessage(keyPackageMessage)
      if (!group || message?.wireformat !== wireformats.mls_key_package) return null
      if (toMember(message.keyPackage.leafNode)?.username !== username) {
        console.warn('MLS: key package is not for the user it was sent for')
        return null
      }
      const proposal = await processKeyPackage({
        context,
        state: group.current,
        keyPackage: message.keyPackage
      })
      return this.commit(group, proposal)
    })
  }

  /** Makes a commit that removes a user. It only takes effect with commitAccepted. */
  async removeMember(groupId: Uint8Array, username: string): Promise<MembershipChange | null> {
    return this.attempt('remove a member', async () => {
      const group = this.groups.get(bytesToHex(groupId))
      if (!group || username === this.identity.username) return null
      const leaf = [...membersOf(group.current.ratchetTree)].find(
        ([, member]) => member?.username === username
      )?.[0]
      if (leaf === undefined) return null
      return this.commit(group, {
        proposalType: defaultProposalTypes.remove,
        remove: { removed: leaf }
      })
    })
  }

  /** Applies our own commit, after the server put it in order. */
  commitAccepted(groupId: Uint8Array): boolean {
    const group = this.groups.get(bytesToHex(groupId))
    const pending = group?.pending
    if (!group || !pending) return false

    // The pending state was made before the messages that arrived meanwhile.
    // Take over their progress, so none of them can be read a second time.
    const old = group.current
    const history = new Map(pending.newState.historicalReceiverData)
    for (const [epoch, data] of history) {
      const latest =
        epoch === old.groupContext.epoch
          ? { ...data, secretTree: old.secretTree }
          : old.historicalReceiverData.get(epoch)
      if (latest) history.set(epoch, latest)
    }
    this.advance(group, { ...pending.newState, historicalReceiverData: history })
    pending.consumed.forEach(zeroOutUint8Array)
    return true
  }

  /** Drops our own commit, if there is one. */
  commitRejected(groupId: Uint8Array): void {
    const group = this.groups.get(bytesToHex(groupId))
    if (group?.pending) {
      group.pending.consumedOnReject.forEach(zeroOutUint8Array)
      group.pending = null
    }
  }

  /** Applies the commit of another member. */
  async processCommit(groupId: Uint8Array, commit: Uint8Array): Promise<boolean> {
    const applied = await this.attempt('process a commit', async () => {
      const group = this.groups.get(bytesToHex(groupId))
      const message = decodePrivateMessage(commit, groupId, contentTypes.commit)
      if (!group || !message) return false
      const current = group.current
      if (message.privateMessage.epoch !== current.groupContext.epoch) {
        console.warn('MLS: commit is for another epoch')
        return false
      }

      const result = await processMessage({ context, state: current, message })
      if (result.kind !== 'newState' || result.newState.groupActiveState.kind !== 'active') return false
      const before = membersOf(current.ratchetTree)
      const after = membersOf(result.newState.ratchetTree)
      const committer = result.senderLeafIndex
      if (
        committer === undefined ||
        !isSameMember(before.get(committer), after.get(committer)) ||
        !this.areMembersValid(after, [...before.values()])
      ) {
        return false
      }
      this.advance(group, result.newState)
      result.consumed.forEach(zeroOutUint8Array)
      return true
    })
    return applied ?? false
  }

  async encrypt(groupId: Uint8Array, content: Uint8Array): Promise<Uint8Array | null> {
    return this.attempt('encrypt a message', async () => {
      const group = this.groups.get(bytesToHex(groupId))
      if (!group) return null
      const result = await createApplicationMessage({ context, state: group.current, message: content })
      group.current = result.newState
      const encoded = encode(mlsMessageEncoder, result.message)
      result.consumed.forEach(zeroOutUint8Array)
      return encoded
    })
  }

  async decrypt(groupId: Uint8Array, data: Uint8Array): Promise<DecryptedMessage | null> {
    return this.attempt('decrypt a message', async () => {
      const group = this.groups.get(bytesToHex(groupId))
      const message = decodePrivateMessage(data, groupId, contentTypes.application)
      if (!group || !message) return null

      this.dropExpiredEpochs(group)
      const epoch = message.privateMessage.epoch
      const tree =
        epoch === group.current.groupContext.epoch
          ? group.current.ratchetTree
          : group.current.historicalReceiverData.get(epoch)?.ratchetTree
      if (!tree) {
        console.warn('MLS: message is from an unknown or expired epoch')
        return null
      }
      // This also checks the signature of the member named as the sender
      const result = await processMessage({ context, state: group.current, message })
      if (result.kind !== 'applicationMessage') return null
      group.current = result.newState
      result.consumed.forEach(zeroOutUint8Array)
      const sender = membersOf(tree).get(result.senderLeafIndex)
      return sender ? { sender, content: result.message } : null
    })
  }

  isInGroup(groupId: Uint8Array): boolean {
    return this.groups.has(bytesToHex(groupId))
  }

  getMembers(groupId: Uint8Array): MlsMember[] {
    const group = this.groups.get(bytesToHex(groupId))
    const members = group ? [...membersOf(group.current.ratchetTree).values()] : []
    return members.filter((member) => member !== null)
  }

  /** Returns -1 if this client isn't in the group. */
  getEpoch(groupId: Uint8Array): number {
    const group = this.groups.get(bytesToHex(groupId))
    return group ? Number(group.current.groupContext.epoch) : -1
  }

  leaveGroup(groupId: Uint8Array): void {
    this.groups.delete(bytesToHex(groupId))
  }

  /** Runs something that fails if data from outside is wrong. */
  private async attempt<T>(what: string, action: () => Promise<T | null>): Promise<T | null> {
    let result: T | null = null
    try {
      result = await action()
    } catch (err) {
      console.warn(`MLS: unable to ${what}:`, (err as Error).message)
    }
    return result
  }

  private async generateKeyPackage(): Promise<OwnKeyPackage> {
    return generateKeyPackageWithKey({
      credential: {
        credentialType: defaultCredentialTypes.basic,
        identity: new TextEncoder().encode(this.identity.username)
      },
      // Same as Java: they are only used during this connection
      lifetime: { notBefore: 0n, notAfter: MAX_UINT64 },
      signatureKeyPair: {
        signKey: this.identity.privateKey.slice(),
        publicKey: hexToBytes(this.identity.signatureKey)
      },
      cipherSuite
    })
  }

  private async takeKeyPackage(references: Set<string>): Promise<OwnKeyPackage | null> {
    let found: OwnKeyPackage | null = null
    for (const candidate of this.unusedKeyPackages) {
      const reference = await makeKeyPackageRef(candidate.publicPackage, cipherSuite.hash)
      if (references.has(bytesToHex(reference))) found = candidate
    }
    this.unusedKeyPackages = this.unusedKeyPackages.filter((own) => own !== found)
    return found
  }

  private async commit(group: GroupState, proposal: Proposal): Promise<MembershipChange | null> {
    if (group.pending) {
      console.warn('MLS: another membership change is pending')
      return null
    }
    const before = [...membersOf(group.current.ratchetTree).values()]
    const result = await createCommit({
      context,
      state: group.current,
      extraProposals: [proposal],
      // Include the tree, so new members don't have to fetch it
      ratchetTreeExtension: true,
      // Always replace our own keys, which ts-mls otherwise skips for an add
      leafNodePatch: {}
    })
    // The commit used up one of our keys even if it is dropped
    group.current = result.newStateOnReject
    if (!this.areMembersValid(membersOf(result.newState.ratchetTree), before)) {
      result.consumedOnReject.forEach(zeroOutUint8Array)
      return null
    }
    group.pending = result
    return {
      commit: encode(mlsMessageEncoder, result.commit),
      welcome: result.welcome ? encode(mlsMessageEncoder, result.welcome) : null
    }
  }

  private advance(group: GroupState, next: ClientState): void {
    group.replacedAt.set(group.current.groupContext.epoch, this.now())
    group.current = next
    group.pending = null
    this.dropExpiredEpochs(group)
  }

  private dropExpiredEpochs(group: GroupState): void {
    const history = group.current.historicalReceiverData
    for (const [epoch, replacedAt] of group.replacedAt) {
      if (this.now() - replacedAt > OLD_EPOCH_LIFETIME_MS || !history.has(epoch)) {
        group.replacedAt.delete(epoch)
      }
    }
    const kept = new Map([...history].filter(([epoch]) => group.replacedAt.has(epoch)))
    group.current = { ...group.current, historicalReceiverData: kept }
  }

  /**
   * Checks that all members have a name and a key of their own, and that the
   * keys are trusted.
   *
   * @param known Members that were checked before
   */
  private areMembersValid(members: Members, known: (MlsMember | null)[]): boolean {
    const usernames = new Set<string>()
    const signatureKeys = new Set<string>()
    const toVerify: MlsMember[] = []
    let valid = true
    // Check all names before asking isTrusted, which may remember what it's asked
    for (const member of members.values()) {
      if (!member || usernames.has(member.username) || signatureKeys.has(member.signatureKey)) {
        console.warn('MLS: group has a member without a valid name, or a duplicate one')
        valid = false
      } else {
        usernames.add(member.username)
        signatureKeys.add(member.signatureKey)
        if (!isSameMember(member, this.identity) && !known.some((k) => isSameMember(k, member))) {
          toVerify.push(member)
        }
      }
    }
    return valid && toVerify.every((member) => this.isTrusted(member))
  }
}

function newGroupState(state: ClientState): GroupState {
  return { current: state, pending: null, replacedAt: new Map() }
}

function decodeMessage(data: Uint8Array): MlsMessage | null {
  // Copy it, since it can be a view of a larger network buffer
  const message = decode(mlsMessageDecoder, Uint8Array.from(data))
  if (!message) console.warn('MLS: malformed message')
  return message ?? null
}

function decodePrivateMessage(
  data: Uint8Array,
  groupId: Uint8Array,
  contentType: number
): (MlsPrivateMessage & { version: 1 }) | null {
  const message = decodeMessage(data)
  const matches =
    message?.wireformat === wireformats.mls_private_message &&
    message.privateMessage.contentType === contentType &&
    bytesToHex(message.privateMessage.groupId) === bytesToHex(groupId)
  if (!matches) console.warn('MLS: unexpected type of message, or one for another group')
  return matches ? message : null
}

function membersOf(tree: RatchetTree): Members {
  const members: Members = new Map()
  // Leaves are at the even indexes
  for (let node = 0; node < tree.length; node += 2) {
    const entry = tree[node]
    if (entry?.nodeType === nodeTypes.leaf) members.set(node / 2, toMember(entry.leaf))
  }
  return members
}

function toMember(leaf: LeafNode): MlsMember | null {
  let member: MlsMember | null = null
  if (leaf.credential.credentialType === defaultCredentialTypes.basic) {
    try {
      // Fail for invalid UTF-8, and keep a byte order mark. Otherwise
      // different names could look the same.
      const username = new TextDecoder('utf-8', { fatal: true, ignoreBOM: true }).decode(
        (leaf.credential as { identity: Uint8Array }).identity
      )
      if (username) member = { username, signatureKey: bytesToHex(leaf.signaturePublicKey) }
    } catch {
      console.warn('MLS: username is not valid UTF-8')
    }
  }
  return member
}

function isSameMember(a: MlsMember | null | undefined, b: MlsMember | null | undefined): boolean {
  return !!a && !!b && a.username === b.username && a.signatureKey === b.signatureKey
}
