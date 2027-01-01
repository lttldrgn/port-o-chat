import { describe, expect, it } from 'vitest'
import { bytesToHex, hexToBytes } from '@noble/hashes/utils.js'
import { cipherSuite, sealWithEphemeralKey } from './cipherSuite'

const text = (s: string): Uint8Array => new TextEncoder().encode(s)

describe('HPKE', () => {
  // RFC 9180, appendix A.1.1
  const info = hexToBytes('4f6465206f6e2061204772656369616e2055726e')
  const ephemeralKey = hexToBytes('52c4a758a802cd8b936eceea314432798d5baf2d7e9235dc084ab1b9cfa2f736')
  const recipientPublic = hexToBytes('3948cfe0ad1ddb695d780e59077195da6c56506b027329794ab02bca80815c4d')
  const recipientPrivate = hexToBytes('4612c550263fc8ad58375df3f557aac531d26850903e55a9f23f21d8534e8ac8')
  const plaintext = hexToBytes('4265617574792069732074727574682c20747275746820626561757479')
  const aad = hexToBytes('436f756e742d30')
  const enc = '37fda3567bdbd628e88668c3c8d7e97d1d1253b6d4ea6d44c150f741f1bf4431'
  const ciphertext =
    'f938558b5d72f1a23810b4be2ab4f84331acc02fc97babc53a52ae8218a355a96d8770ac83d07bea87e13c512a'

  it('matches the test vector of the RFC', async () => {
    const sealed = sealWithEphemeralKey(recipientPublic, ephemeralKey, info, aad, plaintext)
    expect(bytesToHex(sealed.enc)).toBe(enc)
    expect(bytesToHex(sealed.ct)).toBe(ciphertext)

    const key = await cipherSuite.hpke.importPrivateKey(recipientPrivate)
    const opened = await cipherSuite.hpke.open(key, hexToBytes(enc), hexToBytes(ciphertext), info, aad)
    expect(bytesToHex(opened)).toBe(bytesToHex(plaintext))
  })

  it('round-trips with generated keys, and fails with the wrong key or info', async () => {
    const pair = await cipherSuite.hpke.generateKeyPair()
    const other = await cipherSuite.hpke.generateKeyPair()
    const sealed = await cipherSuite.hpke.seal(pair.publicKey, text('hi'), info)
    expect(await cipherSuite.hpke.open(pair.privateKey, sealed.enc, sealed.ct, info)).toEqual(text('hi'))
    await expect(cipherSuite.hpke.open(other.privateKey, sealed.enc, sealed.ct, info)).rejects.toThrow()
    await expect(cipherSuite.hpke.open(pair.privateKey, sealed.enc, sealed.ct, aad)).rejects.toThrow()
  })

  it('exports the same secret on both sides', async () => {
    const pair = await cipherSuite.hpke.generateKeyPair()
    const exported = await cipherSuite.hpke.exportSecret(pair.publicKey, text('ctx'), 32, info)
    const imported = await cipherSuite.hpke.importSecret(pair.privateKey, text('ctx'), exported.enc, 32, info)
    expect(imported).toEqual(exported.secret)
  })
})

it('only accepts the right MAC', async () => {
  const mac = await cipherSuite.hash.mac(text('key'), text('data'))
  expect(await cipherSuite.hash.verifyMac(text('key'), mac, text('data'))).toBe(true)
  expect(await cipherSuite.hash.verifyMac(text('key'), mac.subarray(1), text('data'))).toBe(false)
  expect(await cipherSuite.hash.verifyMac(text('key'), mac, text('date'))).toBe(false)
})
