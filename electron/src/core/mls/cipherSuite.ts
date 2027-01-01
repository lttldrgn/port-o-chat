import { ed25519, x25519 } from '@noble/curves/ed25519.js'
import { gcm } from '@noble/ciphers/aes.js'
import { expand, extract } from '@noble/hashes/hkdf.js'
import { hmac } from '@noble/hashes/hmac.js'
import { sha256 } from '@noble/hashes/sha2.js'
import { concatBytes, randomBytes } from '@noble/hashes/utils.js'
import type { CiphersuiteImpl, Hpke, PrivateKey, PublicKey } from 'ts-mls'

/**
 * MLS_128_DHKEMX25519_AES128GCM_SHA256_Ed25519, the suite the Java app uses,
 * built only on @noble.
 *
 * ts-mls has its own implementations, but those need crypto.subtle at least
 * for HPKE. Browsers don't offer that on a plain http://<lan-ip> page, which
 * is how this app's browser build is served.
 */

const SUITE_ID = 1
const KEY_LENGTH = 16
const NONCE_LENGTH = 12
const HASH_LENGTH = 32

const EMPTY = new Uint8Array()
const encoder = new TextEncoder()
const VERSION_LABEL = encoder.encode('HPKE-v1')
const KEM_ID = Uint8Array.of(0x00, 0x20) // DHKEM(X25519, HKDF-SHA256)
const KEM_SUITE = concatBytes(encoder.encode('KEM'), KEM_ID)
// KEM, HKDF-SHA256 and AES-128-GCM
const HPKE_SUITE = concatBytes(encoder.encode('HPKE'), KEM_ID, Uint8Array.of(0x00, 0x01, 0x00, 0x01))
const MODE_BASE = Uint8Array.of(0x00)

/** ts-mls only passes keys back to this file, so they don't have to be real CryptoKeys. */
interface RawKey {
  type: 'public' | 'private'
  raw: Uint8Array
}

const toPublicKey = (raw: Uint8Array): PublicKey =>
  ({ type: 'public', raw }) satisfies RawKey as unknown as PublicKey
const toPrivateKey = (raw: Uint8Array): PrivateKey =>
  ({ type: 'private', raw }) satisfies RawKey as unknown as PrivateKey
const rawKey = (key: PublicKey | PrivateKey): Uint8Array => (key as unknown as RawKey).raw

// ---- HPKE base mode (RFC 9180) ---------------------------------------------

function labeledExtract(
  suite: Uint8Array,
  salt: Uint8Array,
  label: string,
  ikm: Uint8Array
): Uint8Array {
  return extract(sha256, concatBytes(VERSION_LABEL, suite, encoder.encode(label), ikm), salt)
}

function labeledExpand(
  suite: Uint8Array,
  prk: Uint8Array,
  label: string,
  info: Uint8Array,
  length: number
): Uint8Array {
  const encodedLength = Uint8Array.of(length >> 8, length & 0xff)
  return expand(
    sha256,
    prk,
    concatBytes(encodedLength, VERSION_LABEL, suite, encoder.encode(label), info),
    length
  )
}

interface HpkeContext {
  key: Uint8Array
  nonce: Uint8Array
  exporterSecret: Uint8Array
}

function keySchedule(dh: Uint8Array, enc: Uint8Array, recipient: Uint8Array, info: Uint8Array): HpkeContext {
  const sharedSecret = labeledExpand(
    KEM_SUITE,
    labeledExtract(KEM_SUITE, EMPTY, 'eae_prk', dh),
    'shared_secret',
    concatBytes(enc, recipient),
    HASH_LENGTH
  )
  const context = concatBytes(
    MODE_BASE,
    labeledExtract(HPKE_SUITE, EMPTY, 'psk_id_hash', EMPTY),
    labeledExtract(HPKE_SUITE, EMPTY, 'info_hash', info)
  )
  const secret = labeledExtract(HPKE_SUITE, sharedSecret, 'secret', EMPTY)
  return {
    key: labeledExpand(HPKE_SUITE, secret, 'key', context, KEY_LENGTH),
    nonce: labeledExpand(HPKE_SUITE, secret, 'base_nonce', context, NONCE_LENGTH),
    exporterSecret: labeledExpand(HPKE_SUITE, secret, 'exp', context, HASH_LENGTH)
  }
}

function setupSender(
  publicKey: PublicKey,
  info: Uint8Array,
  ephemeralKey: Uint8Array = x25519.utils.randomSecretKey()
): { enc: Uint8Array; context: HpkeContext } {
  const recipient = rawKey(publicKey)
  const enc = x25519.getPublicKey(ephemeralKey)
  const dh = x25519.getSharedSecret(ephemeralKey, recipient)
  return { enc, context: keySchedule(dh, enc, recipient, info) }
}

function setupReceiver(privateKey: PrivateKey, enc: Uint8Array, info: Uint8Array): HpkeContext {
  const secretKey = rawKey(privateKey)
  const dh = x25519.getSharedSecret(secretKey, enc)
  return keySchedule(dh, enc, x25519.getPublicKey(secretKey), info)
}

function toKeyPair(secretKey: Uint8Array): { privateKey: PrivateKey; publicKey: PublicKey } {
  return { privateKey: toPrivateKey(secretKey), publicKey: toPublicKey(x25519.getPublicKey(secretKey)) }
}

/** Only for checking against the RFC's test vectors, which fix the ephemeral key. */
export function sealWithEphemeralKey(
  publicKey: Uint8Array,
  ephemeralKey: Uint8Array,
  info: Uint8Array,
  aad: Uint8Array,
  plaintext: Uint8Array
): { enc: Uint8Array; ct: Uint8Array } {
  const { enc, context } = setupSender(toPublicKey(publicKey), info, ephemeralKey)
  return { enc, ct: gcm(context.key, context.nonce, aad).encrypt(plaintext) }
}

const hpke = {
  keyLength: KEY_LENGTH,
  nonceLength: NONCE_LENGTH,

  async seal(publicKey, plaintext, info, aad = EMPTY) {
    const { enc, context } = setupSender(publicKey, info)
    return { enc, ct: gcm(context.key, context.nonce, aad).encrypt(plaintext) }
  },
  async open(privateKey, enc, ciphertext, info, aad = EMPTY) {
    const context = setupReceiver(privateKey, enc, info)
    return gcm(context.key, context.nonce, aad).decrypt(ciphertext)
  },
  async exportSecret(publicKey, exporterContext, length, info) {
    const { enc, context } = setupSender(publicKey, info)
    return {
      enc,
      secret: labeledExpand(HPKE_SUITE, context.exporterSecret, 'sec', exporterContext, length)
    }
  },
  async importSecret(privateKey, exporterContext, enc, length, info) {
    const context = setupReceiver(privateKey, enc, info)
    return labeledExpand(HPKE_SUITE, context.exporterSecret, 'sec', exporterContext, length)
  },
  // ts-mls overwrites keys it no longer needs, so don't share its arrays
  importPrivateKey: async (key) => toPrivateKey(key.slice()),
  importPublicKey: async (key) => toPublicKey(key.slice()),
  exportPublicKey: async (key) => rawKey(key).slice(),
  exportPrivateKey: async (key) => rawKey(key).slice(),
  encryptAead: async (key, nonce, aad, plaintext) => gcm(key, nonce, aad ?? EMPTY).encrypt(plaintext),
  decryptAead: async (key, nonce, aad, ciphertext) => gcm(key, nonce, aad ?? EMPTY).decrypt(ciphertext),
  async deriveKeyPair(ikm) {
    const prk = labeledExtract(KEM_SUITE, EMPTY, 'dkp_prk', ikm)
    return toKeyPair(labeledExpand(KEM_SUITE, prk, 'sk', EMPTY, HASH_LENGTH))
  },
  generateKeyPair: async () => toKeyPair(x25519.utils.randomSecretKey())
} satisfies Hpke

function constantTimeEqual(a: Uint8Array, b: Uint8Array): boolean {
  let difference = a.length ^ b.length
  for (let i = 0; i < Math.min(a.length, b.length); i++) difference |= a[i]! ^ b[i]!
  return difference === 0
}

export const cipherSuite: CiphersuiteImpl = {
  id: SUITE_ID,
  hpke,
  kdf: {
    size: HASH_LENGTH,
    extract: async (salt, ikm) => extract(sha256, ikm, salt),
    expand: async (prk, info, length) => expand(sha256, prk, info, length)
  },
  hash: {
    digest: async (data) => sha256(data),
    mac: async (key, data) => hmac(sha256, key, data),
    verifyMac: async (key, mac, data) => constantTimeEqual(mac, hmac(sha256, key, data))
  },
  signature: {
    sign: async (signKey, message) => ed25519.sign(message, signKey),
    verify: async (publicKey, message, signature) => ed25519.verify(signature, message, publicKey),
    keygen: async () => {
      const signKey = ed25519.utils.randomSecretKey()
      return { signKey, publicKey: ed25519.getPublicKey(signKey) }
    }
  },
  rng: { randomBytes: (length) => randomBytes(length) }
}
