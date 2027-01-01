import {
  constants,
  createCipheriv,
  createDecipheriv,
  createPublicKey,
  generateKeyPair,
  privateDecrypt,
  publicEncrypt,
  randomBytes,
  type KeyObject
} from 'node:crypto'
import { promisify } from 'node:util'
import type { FrameCipher } from '@core/codec'

/**
 * The Java app's connection encryption (EncryptionManager.java). The client
 * sends an RSA public key, and the server uses it to hand over an AES key.
 *
 * This hides who talks to whom from others on the network. It doesn't protect
 * from the server, or from somebody who can replace the client's RSA key. The
 * chat messages have their own end-to-end encryption (see core/mls).
 */

const RSA_KEY_BITS = 2048
const MAX_RSA_KEY_BITS = 8192
const AES_KEY_LENGTH = 32
const IV_LENGTH = 12
const TAG_LENGTH = 16
// Node uses oaepHash for MGF1 too, like the Java side
const OAEP = { padding: constants.RSA_PKCS1_OAEP_PADDING, oaepHash: 'sha256' }

export interface ClientKeys {
  /** X.509 SubjectPublicKeyInfo, as Java's PublicKey.getEncoded returns it. */
  publicKey: Buffer
  privateKey: KeyObject
}

let clientKeys: Promise<ClientKeys> | null = null

/** Generating a key is slow, so all connections of this process share one. */
export function getClientKeys(): Promise<ClientKeys> {
  clientKeys ??= promisify(generateKeyPair)('rsa', { modulusLength: RSA_KEY_BITS }).then((pair) => ({
    publicKey: pair.publicKey.export({ type: 'spki', format: 'der' }),
    privateKey: pair.privateKey
  }))
  return clientKeys
}

/** The server's side: makes the key for a connection. Throws if the client's public key isn't usable. */
export function createConnectionKey(clientPublicKey: Uint8Array): { key: Buffer; encryptedKey: Buffer } {
  const publicKey = createPublicKey({ key: Buffer.from(clientPublicKey), format: 'der', type: 'spki' })
  const bits = publicKey.asymmetricKeyDetails?.modulusLength ?? 0
  if (publicKey.asymmetricKeyType !== 'rsa' || bits < RSA_KEY_BITS || bits > MAX_RSA_KEY_BITS) {
    throw new Error('not an RSA key of a supported size')
  }
  const key = randomBytes(AES_KEY_LENGTH)
  return { key, encryptedKey: publicEncrypt({ key: publicKey, ...OAEP }, key) }
}

/** The client's side. Throws if the key isn't for this client. */
export function openConnectionKey(privateKey: KeyObject, encryptedKey: Uint8Array): Buffer {
  const key = privateDecrypt({ key: privateKey, ...OAEP }, encryptedKey)
  if (key.length !== AES_KEY_LENGTH) throw new Error('unexpected length of the connection key')
  return key
}

/** AES-256-GCM with the layout of Java's EncryptedData: IV and ciphertext, each after its length. */
export class ConnectionCipher implements FrameCipher {
  constructor(private readonly key: Buffer) {}

  seal(data: Buffer): Buffer {
    const iv = randomBytes(IV_LENGTH)
    const cipher = createCipheriv('aes-256-gcm', this.key, iv)
    const encrypted = Buffer.concat([cipher.update(data), cipher.final(), cipher.getAuthTag()])
    return Buffer.concat([uint32(iv.length), iv, uint32(encrypted.length), encrypted])
  }

  open(data: Buffer): Buffer {
    const ivStart = 4
    const dataStart = ivStart + IV_LENGTH + 4
    if (
      data.length < dataStart + TAG_LENGTH ||
      data.readUInt32BE(0) !== IV_LENGTH ||
      data.readUInt32BE(dataStart - 4) !== data.length - dataStart
    ) {
      throw new Error('malformed encrypted data')
    }
    const decipher = createDecipheriv(
      'aes-256-gcm',
      this.key,
      data.subarray(ivStart, ivStart + IV_LENGTH),
      { authTagLength: TAG_LENGTH }
    )
    decipher.setAuthTag(data.subarray(data.length - TAG_LENGTH))
    return Buffer.concat([
      decipher.update(data.subarray(dataStart, data.length - TAG_LENGTH)),
      decipher.final()
    ])
  }
}

function uint32(value: number): Buffer {
  const buffer = Buffer.alloc(4)
  buffer.writeUInt32BE(value)
  return buffer
}
