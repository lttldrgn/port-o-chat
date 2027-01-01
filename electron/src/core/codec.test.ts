import { randomBytes } from 'node:crypto'
import { describe, expect, it } from 'vitest'
import { MAX_FRAME_SIZE, MAX_PROTOBUF_SIZE } from '@shared/constants'
import { ConnectionCipher } from '../main/net/connectionCrypto'
import { CodecError, decodeFrame, encodeFrame } from './codec'
import { FrameStreamParser } from './framing'
import { portochat } from '@proto/portochat'

function roundTripPayload(message: portochat.IPortoChatMessage): Buffer {
  const wire = encodeFrame(message)
  const parser = new FrameStreamParser()
  const frames = parser.push(wire)
  expect(frames).toHaveLength(1)
  return frames[0]!
}

describe('encodeFrame / decodeFrame round trip', () => {
  it('round-trips a ChatMessage', () => {
    const payload = roundTripPayload({
      chatMessage: {
        senderId: 'sender-1',
        destinationId: '#general',
        isChannel: true,
        encryptedContent: new Uint8Array([1, 2, 3])
      }
    })
    const decoded = decodeFrame(payload)
    expect(decoded?.chatMessage?.senderId).toBe('sender-1')
    expect(decoded?.chatMessage?.destinationId).toBe('#general')
    expect(Array.from(decoded?.chatMessage?.encryptedContent ?? [])).toEqual([1, 2, 3])
  })

  it('writes the time as a 64-bit number', () => {
    const before = Date.now()
    const time = Number(roundTripPayload({ ping: { timestamp: 1 } }).readBigInt64BE(6))
    expect(time).toBeGreaterThanOrEqual(before)
    expect(time).toBeLessThanOrEqual(Date.now())
  })

  it('fits the largest allowed message in an encrypted frame, and refuses a larger one', () => {
    const cipher = new ConnectionCipher(randomBytes(32))
    const messageOfSize = (size: number): portochat.IPortoChatMessage => {
      const empty = { groupWelcome: { welcome: new Uint8Array(size) } }
      const overhead = portochat.PortoChatMessage.encode(empty).finish().length - size
      return { groupWelcome: { welcome: new Uint8Array(size - overhead) } }
    }
    const frame = encodeFrame(messageOfSize(MAX_PROTOBUF_SIZE), cipher)
    expect(frame.length).toBe(2 + MAX_FRAME_SIZE)
    expect(decodeFrame(frame.subarray(2), cipher)?.groupWelcome).toBeTruthy()
    expect(() => encodeFrame(messageOfSize(MAX_PROTOBUF_SIZE + 1), cipher)).toThrow(CodecError)
  })
})

describe('connection encryption', () => {
  const cipher = new ConnectionCipher(randomBytes(32))

  it('round-trips a message, with the flag set', () => {
    const payload = encodeFrame({ ping: { timestamp: 7 } }, cipher).subarray(2)
    expect(payload[0]).toBe(1)
    expect(Number(decodeFrame(payload, cipher)?.ping?.timestamp)).toBe(7)
  })

  it('ignores an unencrypted frame on an encrypted connection, and the other way around', () => {
    const plain = encodeFrame({ ping: { timestamp: 7 } }).subarray(2)
    const encrypted = encodeFrame({ ping: { timestamp: 7 } }, cipher).subarray(2)
    expect(decodeFrame(plain, cipher)).toBeNull()
    expect(decodeFrame(encrypted)).toBeNull()
  })

  it('rejects data that was changed or encrypted with another key', () => {
    const payload = encodeFrame({ ping: { timestamp: 7 } }, cipher).subarray(2)
    expect(() => decodeFrame(payload, new ConnectionCipher(randomBytes(32)))).toThrow(CodecError)
    payload[payload.length - 20]! ^= 1
    expect(() => decodeFrame(payload, cipher)).toThrow(CodecError)
    expect(() => decodeFrame(Buffer.from([1, ...Array<number>(20).fill(0)]), cipher)).toThrow(CodecError)
  })
})

describe('decodeFrame hostile-input handling', () => {
  it('rejects a truncated payload', () => {
    const payload = roundTripPayload({ ping: { timestamp: 1 } })
    const truncated = payload.subarray(0, payload.length - 3)
    expect(() => decodeFrame(truncated)).toThrow(CodecError)
  })

  it('rejects a payload shorter than the minimum header', () => {
    expect(() => decodeFrame(Buffer.alloc(5))).toThrow(CodecError)
  })

  it('rejects an unsupported encryption flag', () => {
    const payload = roundTripPayload({ ping: { timestamp: 1 } })
    const corrupted = Buffer.from(payload)
    corrupted.writeUInt8(2, 0)
    expect(() => decodeFrame(corrupted)).toThrow(CodecError)
  })

  it('rejects an unknown message type byte', () => {
    const payload = roundTripPayload({ ping: { timestamp: 1 } })
    const corrupted = Buffer.from(payload)
    corrupted.writeUInt8(0x7f, 1) // msgType, only 0x00 is ever valid
    expect(() => decodeFrame(corrupted)).toThrow(CodecError)
  })

  it('rejects a bodyLen that does not match the protobuf length field', () => {
    const payload = roundTripPayload({ ping: { timestamp: 1 } })
    const corrupted = Buffer.from(payload)
    corrupted.writeInt32BE(999999, 2) // bodyLen field, offset 2 (after flag+msgType)
    expect(() => decodeFrame(corrupted)).toThrow(CodecError)
  })

  it('rejects a protobufLen that claims more bytes than are present', () => {
    const payload = roundTripPayload({ ping: { timestamp: 1 } })
    const corrupted = Buffer.from(payload)
    const claimedLen = corrupted.readInt32BE(14) + 500
    corrupted.writeInt32BE(claimedLen, 14) // protobufLen field
    corrupted.writeInt32BE(13 + 4 + claimedLen, 2) // keep bodyLen internally consistent
    expect(() => decodeFrame(corrupted)).toThrow(CodecError)
  })

  it('rejects garbage protobuf bytes with a well-formed header', () => {
    const junkProtobuf = Buffer.from([0xff, 0xff, 0xff, 0xff, 0xff])
    const header = Buffer.alloc(1 + 13 + 4)
    header.writeUInt8(0, 0)
    header.writeUInt8(0, 1)
    header.writeInt32BE(13 + 4 + junkProtobuf.length, 2)
    header.writeBigInt64BE(0n, 6)
    header.writeInt32BE(junkProtobuf.length, 14)
    const payload = Buffer.concat([header, junkProtobuf])
    expect(() => decodeFrame(payload)).toThrow(CodecError)
  })
})
