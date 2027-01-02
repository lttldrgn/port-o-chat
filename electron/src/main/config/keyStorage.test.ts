import { appendFileSync, mkdirSync, mkdtempSync, readdirSync, readFileSync, rmSync, statSync, writeFileSync } from 'node:fs'
import { tmpdir } from 'node:os'
import { join } from 'node:path'
import { afterEach, beforeEach, describe, expect, it } from 'vitest'
import { FileKeyStorage } from './keyStorage'

// SHA-256 of "bob"
const BOB = '81b637d8fcd2c6da6359e6963113a1170de795e4b725b84d1e0b4cfd9ec58ce9'
const key = (value: number): Uint8Array => new Uint8Array(32).fill(value)

describe('FileKeyStorage', () => {
  let folder: string
  let storage: FileKeyStorage
  beforeEach(() => {
    folder = join(mkdtempSync(join(tmpdir(), 'portochat-keys-')), 'keys')
    storage = new FileKeyStorage(folder)
  })
  afterEach(() => rmSync(join(folder, '..'), { recursive: true, force: true }))

  it('keeps identities across instances, whatever the name', () => {
    const names = ['../../evil', 'CON', 'a/b:c*?', 'ü', 'A', 'a']
    for (const name of names) expect(storage.getIdentity(name)).toBeNull()
    names.forEach((name, i) => storage.addIdentity(name, key(i)))
    const later = new FileKeyStorage(folder)
    names.forEach((name, i) => expect(later.getIdentity(name)).toEqual(key(i)))
    expect(readdirSync(folder)).toHaveLength(names.length) // no temporary files left
  })

  it('never replaces an identity', () => {
    storage.addIdentity('bob', key(1))
    expect(() => storage.addIdentity('bob', key(2))).toThrow()
    expect(storage.getIdentity('bob')).toEqual(key(1))
    expect(readdirSync(folder)).toHaveLength(1)
  })

  it('uses the files of the Java app', () => {
    storage.addIdentity('bob', key(0))
    storage.setKnownKey('bob', 'server:1', 'bob smith', 'aa')
    expect(readFileSync(join(folder, `identity-${BOB}.key`), 'utf8')).toBe(`${'A'.repeat(43)}=`)
    const file = join(folder, `known-keys-${BOB}`)
    expect(readFileSync(file, 'utf8')).toBe('c2VydmVyOjE= Ym9iIHNtaXRo aa\n')

    appendFileSync(file, 'c2VydmVyOjE= Ym9iIHNtaXRo bb\n')
    expect(storage.getKnownKey('bob', 'server:1', 'bob smith')).toBe('bb')
  })

  it('keeps known keys for each login, server and user', () => {
    storage.setKnownKey('me', 'server:1', 'bob', 'aa')
    storage.setKnownKey('me', 'server:1', 'bob', 'bb')
    expect(storage.getKnownKey('me', 'server:1', 'bob')).toBe('bb')
    expect(storage.getKnownKey('other', 'server:1', 'bob')).toBeNull()
    expect(storage.getKnownKey('me', 'server:2', 'bob')).toBeNull()
    expect(storage.getKnownKey('me', 'server:1', 'bo')).toBeNull()
  })

  it.skipIf(process.platform === 'win32')('is only readable for this user', () => {
    storage.addIdentity('bob', key(1))
    storage.setKnownKey('bob', 'server:1', 'alice', 'aa')
    for (const file of readdirSync(folder)) expect(statSync(join(folder, file)).mode & 0o077).toBe(0)
    expect(statSync(folder).mode & 0o077).toBe(0)
  })

  it('fails for a damaged identity instead of treating it as missing', () => {
    mkdirSync(folder)
    for (const content of ['', 'damaged', `${'A'.repeat(42)}!=`, `!${'A'.repeat(43)}=`]) {
      writeFileSync(join(folder, `identity-${BOB}.key`), content)
      expect(() => storage.getIdentity('bob')).toThrow()
    }
  })
})
