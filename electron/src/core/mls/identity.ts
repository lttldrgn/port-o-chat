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
  /** Returns null only if nothing was stored under this name. */
  get(name: string): string | null
  set(name: string, value: string): void
}

/** Keeps the keys until the app closes. For tests, and browsers without usable storage. */
export class MemoryKeyStorage implements KeyStorage {
  private readonly values = new Map<string, string>()

  get(name: string): string | null {
    return this.values.get(name) ?? null
  }

  set(name: string, value: string): void {
    this.values.set(name, value)
  }
}

// JSON keeps the parts apart whatever characters the names contain
const entryName = (...parts: string[]): string => JSON.stringify(parts)

/**
 * Loads the identity of a user, or creates it the first time. Throws if the
 * storage fails or the stored key is damaged. It is never replaced then, because
 * other users would see the new key as somebody else.
 */
export function loadOrCreateIdentity(storage: KeyStorage, username: string): MlsIdentity {
  const name = entryName('identity', username)
  const stored = storage.get(name)
  const privateKey = stored !== null ? hexToBytes(stored) : ed25519.utils.randomSecretKey()
  const signatureKey = bytesToHex(ed25519.getPublicKey(privateKey))
  if (stored === null) storage.set(name, bytesToHex(privateKey))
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
      const known = this.storage.get(this.nameFor(member.username))
      if (known === null) this.storage.set(this.nameFor(member.username), member.signatureKey)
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
      key = this.storage.get(this.nameFor(username))
    } catch (err) {
      console.error('Unable to read the key of a user', err)
    }
    return key
  }

  /** Trusts this key from now on, instead of the user's earlier one. Returns false if it can't be stored. */
  accept(member: MlsMember): boolean {
    let accepted = false
    try {
      this.storage.set(this.nameFor(member.username), member.signatureKey)
      accepted = true
    } catch (err) {
      console.error('Unable to store the key of a user', err)
    }
    return accepted
  }

  private nameFor(username: string): string {
    return entryName('known-key', this.login, this.server, username)
  }
}
