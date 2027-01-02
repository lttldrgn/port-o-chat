import { afterEach, describe, expect, it, vi } from 'vitest'
import { KnownKeys, loadOrCreateIdentity, MemoryKeyStorage, type KeyStorage } from './identity'

const fail = (): never => {
  throw new Error('disk error')
}
const broken: KeyStorage = {
  getIdentity: fail,
  addIdentity: fail,
  getKnownKey: fail,
  setKnownKey: fail
}

afterEach(() => vi.restoreAllMocks())

describe('loadOrCreateIdentity', () => {
  it('returns the same key for the same name, and another one for other names', () => {
    const storage = new MemoryKeyStorage()
    const first = loadOrCreateIdentity(storage, 'alice')
    expect(loadOrCreateIdentity(storage, 'alice')).toEqual(first)
    expect(loadOrCreateIdentity(storage, 'bob').signatureKey).not.toBe(first.signatureKey)
  })

  it('fails instead of replacing a key it cannot read', () => {
    expect(() => loadOrCreateIdentity(broken, 'alice')).toThrow()
    const damaged: KeyStorage = {
      ...broken,
      getIdentity: () => new Uint8Array(5),
      addIdentity: vi.fn()
    }
    expect(() => loadOrCreateIdentity(damaged, 'alice')).toThrow()
    expect(damaged.addIdentity).not.toHaveBeenCalled()
  })
})

describe('KnownKeys', () => {
  it('trusts the first key, and another one only once accepted', () => {
    const storage = new MemoryKeyStorage()
    const keys = new KnownKeys(storage, 'me', 'server:1')
    expect(keys.isTrusted({ username: 'bob', signatureKey: 'a' })).toBe(true)
    expect(keys.isTrusted({ username: 'bob', signatureKey: 'b' })).toBe(false)
    expect(keys.getKey('bob')).toBe('a')
    expect(keys.accept({ username: 'bob', signatureKey: 'b' })).toBe(true)

    const later = new KnownKeys(storage, 'me', 'server:1')
    expect(later.isTrusted({ username: 'bob', signatureKey: 'b' })).toBe(true)
    expect(later.isTrusted({ username: 'bob', signatureKey: 'a' })).toBe(false)
  })

  it('keeps servers and logins apart', () => {
    const storage = new MemoryKeyStorage()
    new KnownKeys(storage, 'me', 'server:1').isTrusted({ username: 'bob', signatureKey: 'a' })
    expect(new KnownKeys(storage, 'me', 'server:2').getKey('bob')).toBeNull()
    expect(new KnownKeys(storage, 'other', 'server:1').getKey('bob')).toBeNull()
  })

  it('trusts nobody if the storage fails', () => {
    vi.spyOn(console, 'error').mockImplementation(() => {})
    const keys = new KnownKeys(broken, 'me', 'server:1')
    expect(keys.isTrusted({ username: 'bob', signatureKey: 'a' })).toBe(false)
    expect(keys.accept({ username: 'bob', signatureKey: 'a' })).toBe(false)
    expect(keys.getKey('bob')).toBeNull()
  })
})
