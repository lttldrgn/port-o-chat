import { createHash, randomUUID } from 'node:crypto'
import { mkdirSync, readFileSync, renameSync, rmSync, writeFileSync } from 'node:fs'
import { join } from 'node:path'
import type { KeyStorage } from '@core/mls/identity'

/**
 * Keeps encryption keys in a folder that only this user can read, unprotected
 * otherwise, just like the Java app. This and config/settings.ts are all this
 * app writes to disk. Chat messages must never get here.
 *
 * Every key has its own file, so that several instances of the app can run at
 * the same time without overwriting each other's keys.
 */
export class FileKeyStorage implements KeyStorage {
  constructor(private readonly folder: string) {}

  get(name: string): string | null {
    let content: string | null = null
    try {
      content = readFileSync(this.pathFor(name), 'utf8')
    } catch (err) {
      // Anything else must not look like a missing key, which would be replaced
      if ((err as NodeJS.ErrnoException).code !== 'ENOENT') throw err
    }
    return content === null ? null : parseEntry(content, name)
  }

  set(name: string, value: string): void {
    mkdirSync(this.folder, { recursive: true, mode: 0o700 })
    // Write another file first, so a crash can't leave half a key
    const temporary = join(this.folder, `${randomUUID()}.tmp`)
    try {
      writeFileSync(temporary, JSON.stringify({ name, value }), { mode: 0o600, flush: true })
      renameSync(temporary, this.pathFor(name))
    } catch (err) {
      rmSync(temporary, { force: true })
      throw err
    }
  }

  /** Names contain what users typed, which may not work as a file name. */
  private pathFor(name: string): string {
    return join(this.folder, `${createHash('sha256').update(name).digest('hex')}.json`)
  }
}

function parseEntry(content: string, name: string): string {
  const entry = JSON.parse(content) as { name?: unknown; value?: unknown } | null
  if (entry?.name !== name || typeof entry.value !== 'string') {
    throw new Error('A stored encryption key is damaged')
  }
  return entry.value
}
