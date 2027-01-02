import { ed25519 } from '@noble/curves/ed25519.js'
import { bytesToHex, hexToBytes } from '@noble/hashes/utils.js'

/**
 * A member of an MLS group, as the other members see it. The signature key (in
 * hex) is what identifies a user, since the server could hand out any name.
 */
export interface MlsMember {
  username: string
  signatureKey: string
}

/**
 * The username and long-lived signature key this client uses in MLS groups.
 * Each username has its own key, since a key can only be in a group once.
 */
export interface MlsIdentity extends MlsMember {
  privateKey: Uint8Array
}

/**
 * Small, synchronous store for encryption keys. Chat content never goes in
 * here. Both methods throw if the storage fails.
 */
export interface KeyStorage {
  /** Returns the private key of a user of this computer. Null only if there is none. */
  getIdentity(username: string): Uint8Array | null
  /** Stores the private key of a new user. Throws if the user already has one. */
  addIdentity(username: string, privateKey: Uint8Array): void
  /** Returns the key (in hex) that a login trusts for a user. Null only if there is none. */
  getKnownKey(login: string, server: string, username: string): string | null
  /** Replaces the key that a login trusts for a user. */
  setKnownKey(login: string, server: string, username: string, signatureKey: string): void
}

/** Keeps the keys as texts with a name, for places like localStorage. */
export class NamedKeyStorage implements KeyStorage {
  constructor(
    private readonly read: (name: string) => string | null,
    private readonly write: (name: string, value: string) => void
  ) {}

  getIdentity(username: string): Uint8Array | null {
    const stored = this.read(entryName('identity', username))
    return stored === null ? null : hexToBytes(stored)
  }

  addIdentity(username: string, privateKey: Uint8Array): void {
    const name = entryName('identity', username)
    if (this.read(name) !== null) throw new Error('This user already has a key')
    this.write(name, bytesToHex(privateKey))
  }

  getKnownKey(login: string, server: string, username: string): string | null {
    return this.read(entryName('known-key', login, server, username))
  }

  setKnownKey(login: string, server: string, username: string, signatureKey: string): void {
    this.write(entryName('known-key', login, server, username), signatureKey)
  }
}

/** Keeps the keys until the app closes. For tests, and browsers without usable storage. */
export class MemoryKeyStorage extends NamedKeyStorage {
  constructor() {
    const values = new Map<string, string>()
    super(
      (name) => values.get(name) ?? null,
      (name, value) => values.set(name, value)
    )
  }
}

// JSON keeps the parts apart whatever characters the names contain
function entryName(...parts: string[]): string {
  return JSON.stringify(parts)
}

/**
 * Loads the identity of a user, or creates it the first time. Throws if the
 * storage fails or the stored key is damaged. It is never replaced then, because
 * other users would see the new key as somebody else.
 */
export function loadOrCreateIdentity(storage: KeyStorage, username: string): MlsIdentity {
  const stored = storage.getIdentity(username)
  const privateKey = stored ?? ed25519.utils.randomSecretKey()
  const signatureKey = bytesToHex(ed25519.getPublicKey(privateKey))
  if (stored === null) storage.addIdentity(username, privateKey)
  return { username, signatureKey, privateKey }
}

/**
 * Remembers the first signature key seen for each username, and only trusts
 * that key until the user accepts another one. Names are only unique on one
 * server, so keys are kept for each server, and for each login on this computer.
 */
export class KnownKeys {
  constructor(
    private readonly storage: KeyStorage,
    private readonly login: string,
    private readonly server: string
  ) {}

  /** Trusts and stores the key if it is the first one for this user. */
  isTrusted(member: MlsMember): boolean {
    let trusted = false
    try {
      const known = this.storage.getKnownKey(this.login, this.server, member.username)
      if (known === null) this.store(member)
      trusted = known === null || known === member.signatureKey
    } catch (err) {
      // Without the storage a changed key would go unnoticed
      console.error('Unable to check the key of a user', err)
    }
    return trusted
  }

  getKey(username: string): string | null {
    let key: string | null = null
    try {
      key = this.storage.getKnownKey(this.login, this.server, username)
    } catch (err) {
      console.error('Unable to read the key of a user', err)
    }
    return key
  }

  /** Trusts this key from now on, instead of the user's earlier one. Returns false if it can't be stored. */
  accept(member: MlsMember): boolean {
    let accepted = false
    try {
      this.store(member)
      accepted = true
    } catch (err) {
      console.error('Unable to store the key of a user', err)
    }
    return accepted
  }

  private store(member: MlsMember): void {
    this.storage.setKnownKey(this.login, this.server, member.username, member.signatureKey)
  }
}
