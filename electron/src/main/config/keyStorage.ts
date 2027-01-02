import { createHash, randomUUID } from 'node:crypto'
import { appendFileSync, linkSync, mkdirSync, readFileSync, rmSync, writeFileSync } from 'node:fs'
import { join } from 'node:path'
import type { KeyStorage } from '@core/mls/identity'

const PRIVATE_KEY_LENGTH = 32

/**
 * Keeps encryption keys in the same files as the Java app, so that a user has
 * the same key in both. The format must match IdentityStore.java and
 * KnownKeys.java. This and config/settings.ts are all this app writes to disk.
 * Chat messages must never get here.
 *
 * Other instances of both apps can use the files at the same time. They are
 * read every time, and never rewritten.
 */
export class FileKeyStorage implements KeyStorage {
  constructor(private readonly folder: string) {}

  getIdentity(username: string): Uint8Array | null {
    const content = readIfExists(this.identityPath(username))
    return content === null ? null : decodePrivateKey(content.trim())
  }

  addIdentity(username: string, privateKey: Uint8Array): void {
    this.createFolder()
    // Write another file first, so a crash can't leave half a key
    const temporary = join(this.folder, `identity${randomUUID()}.tmp`)
    try {
      writeFileSync(temporary, encode(privateKey), { mode: 0o600, flush: true })
      // Unlike renaming, this fails if the other app just created a key
      linkSync(temporary, this.identityPath(username))
    } finally {
      rmSync(temporary, { force: true })
    }
  }

  getKnownKey(login: string, server: string, username: string): string | null {
    const prefix = linePrefix(server, username)
    const lines = (readIfExists(this.knownKeysPath(login)) ?? '').split(/\r?\n/)
    // A key that was accepted later is further down
    const last = lines.filter((line) => line.startsWith(prefix)).pop()
    return last === undefined ? null : last.slice(prefix.length)
  }

  setKnownKey(login: string, server: string, username: string, signatureKey: string): void {
    this.createFolder()
    appendFileSync(this.knownKeysPath(login), `${linePrefix(server, username)}${signatureKey}\n`, {
      mode: 0o600
    })
  }

  private createFolder(): void {
    mkdirSync(this.folder, { recursive: true, mode: 0o700 })
  }

  private identityPath(username: string): string {
    return join(this.folder, `identity-${hash(username)}.key`)
  }

  private knownKeysPath(login: string): string {
    return join(this.folder, `known-keys-${hash(login)}`)
  }
}

/** Names can have characters that don't work in a file name. */
function hash(name: string): string {
  return createHash('sha256').update(name, 'utf8').digest('hex')
}

function encode(data: string | Uint8Array): string {
  const bytes = typeof data === 'string' ? Buffer.from(data, 'utf8') : Buffer.from(data)
  return bytes.toString('base64')
}

/** The parts are encoded, because names can have any character. */
function linePrefix(server: string, username: string): string {
  return `${encode(server)} ${encode(username)} `
}

function decodePrivateKey(encoded: string): Uint8Array {
  const key = new Uint8Array(Buffer.from(encoded, 'base64'))
  // Buffer skips invalid characters instead of failing
  if (key.length !== PRIVATE_KEY_LENGTH || encode(key) !== encoded) {
    throw new Error('A stored encryption key is damaged')
  }
  return key
}

/** Any other problem must not look like a missing key, which would be replaced. */
function readIfExists(path: string): string | null {
  let content: string | null = null
  try {
    content = readFileSync(path, 'utf8')
  } catch (err) {
    if ((err as NodeJS.ErrnoException).code !== 'ENOENT') throw err
  }
  return content
}
