import { mkdtempSync, readdirSync, rmSync, statSync, writeFileSync } from 'node:fs'
import { tmpdir } from 'node:os'
import { join } from 'node:path'
import { afterEach, beforeEach, describe, expect, it } from 'vitest'
import { FileKeyStorage } from './keyStorage'

describe('FileKeyStorage', () => {
  let folder: string
  beforeEach(() => {
    folder = join(mkdtempSync(join(tmpdir(), 'portochat-keys-')), 'keys')
  })
  afterEach(() => rmSync(join(folder, '..'), { recursive: true, force: true }))

  it('keeps values across instances, whatever the name', () => {
    const storage = new FileKeyStorage(folder)
    const names = ['../../evil', 'CON', 'a/b:c*?', 'ü', 'A', 'a']
    for (const name of names) expect(storage.get(name)).toBeNull()
    for (const name of names) storage.set(name, `value of ${name}`)
    const later = new FileKeyStorage(folder)
    for (const name of names) expect(later.get(name)).toBe(`value of ${name}`)
    later.set('a', 'new')
    expect(storage.get('a')).toBe('new')
    expect(readdirSync(folder)).toHaveLength(names.length) // no temporary files left
  })

  it.skipIf(process.platform === 'win32')('is only readable for this user', () => {
    new FileKeyStorage(folder).set('a', 'b')
    expect(statSync(join(folder, readdirSync(folder)[0]!)).mode & 0o077).toBe(0)
    expect(statSync(folder).mode & 0o077).toBe(0)
  })

  it('fails for a damaged file instead of treating it as missing', () => {
    const storage = new FileKeyStorage(folder)
    storage.set('a', 'b')
    writeFileSync(join(folder, readdirSync(folder)[0]!), '{"name":"a"')
    expect(() => storage.get('a')).toThrow()
  })
})
