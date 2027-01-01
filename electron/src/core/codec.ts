import { LEGACY_HEADER_LENGTH, MAX_PROTOBUF_SIZE } from '@shared/constants'
import { portochat } from '@proto/portochat'
import { wrapFrame } from './framing'

/**
 * Thrown for anything wrong inside a frame's payload (bad header, size
 * mismatch, undecodable protobuf, unsupported flag/type). Like FramingError,
 * the only safe response is to close the connection — never guess at
 * recovery.
 */
export class CodecError extends Error {}

const MSG_TYPE_PROTO_MESSAGE = 0x00

/**
 * Minimum possible payload: 1 (encryption flag) + 13 (legacy DefaultData
 * header: msgType + bodyLen + timestamp) + 4 (protobuf length prefix).
 */
const MIN_PAYLOAD_LENGTH = 1 + LEGACY_HEADER_LENGTH + 4

const FLAG_PLAIN = 0x00
const FLAG_ENCRYPTED = 0x01

/** Encrypts or decrypts everything in a frame after the flag. Opening throws if the data was tampered with. */
export interface FrameCipher {
  seal(data: Buffer): Buffer
  open(data: Buffer): Buffer
}

/**
 * Encodes a PortoChatMessage into the exact byte layout the Java
 * ConnectionHandler/ChatHandler/ProtoMessage classes read, wrapped with the
 * outer length prefix and ready to write to a socket.
 *
 * @param cipher Set once the connection is encrypted (see main/net/connectionCrypto.ts)
 */
export function encodeFrame(message: portochat.IPortoChatMessage, cipher?: FrameCipher): Buffer {
  const protobufBytes = portochat.PortoChatMessage.encode(message).finish()
  if (protobufBytes.length > MAX_PROTOBUF_SIZE) {
    throw new CodecError(
      `protobuf payload of ${protobufBytes.length} bytes exceeds MAX_PROTOBUF_SIZE`
    )
  }

  const body = Buffer.alloc(LEGACY_HEADER_LENGTH + 4 + protobufBytes.length)
  let offset = body.writeUInt8(MSG_TYPE_PROTO_MESSAGE, 0)
  offset = body.writeInt32BE(body.length, offset)
  // Two halves, since not every browser Buffer polyfill can write a BigInt
  const now = Date.now()
  offset = body.writeUInt32BE(Math.floor(now / 2 ** 32), offset)
  offset = body.writeUInt32BE(now % 2 ** 32, offset)
  offset = body.writeInt32BE(protobufBytes.length, offset)
  body.set(protobufBytes, offset)

  return wrapFrame(
    cipher
      ? Buffer.concat([Buffer.from([FLAG_ENCRYPTED]), cipher.seal(body)])
      : Buffer.concat([Buffer.from([FLAG_PLAIN]), body])
  )
}

/**
 * Decodes one frame payload (post outer-length-prefix, as produced by
 * FrameStreamParser) into a PortoChatMessage. Validates every length field
 * against the others before trusting any of them — every inbound frame is
 * treated as hostile input.
 *
 * @returns Null for a frame that has to be ignored: an unencrypted one on an
 *          encrypted connection (it could come from somebody else on the
 *          network, or was sent just before encryption was turned on), or an
 *          encrypted one before there is a key
 */
export function decodeFrame(
  payload: Buffer,
  cipher?: FrameCipher
): portochat.PortoChatMessage | null {
  if (payload.length < MIN_PAYLOAD_LENGTH) {
    throw new CodecError(`frame payload of ${payload.length} bytes is too short`)
  }
  const flag = payload.readUInt8(0)
  if (flag !== FLAG_PLAIN && flag !== FLAG_ENCRYPTED) {
    throw new CodecError(`unsupported encryption flag ${flag}`)
  }
  const encrypted = flag === FLAG_ENCRYPTED
  return encrypted === (cipher !== undefined) ? decodeBody(openBody(payload.subarray(1), cipher)) : null
}

function openBody(data: Buffer, cipher: FrameCipher | undefined): Buffer {
  let body = data
  if (cipher) {
    try {
      body = cipher.open(data)
    } catch (err) {
      throw new CodecError(`failed to decrypt frame: ${(err as Error).message}`)
    }
    if (body.length < LEGACY_HEADER_LENGTH + 4) throw new CodecError('decrypted frame is too short')
  }
  return body
}

function decodeBody(body: Buffer): portochat.PortoChatMessage {
  const msgType = body.readUInt8(0)
  if (msgType !== MSG_TYPE_PROTO_MESSAGE) {
    throw new CodecError(`unknown message type ${msgType}`)
  }
  const bodyLen = body.readInt32BE(1)
  // followed by the timestamp: informational only, not validated
  const protobufLen = body.readInt32BE(LEGACY_HEADER_LENGTH)
  const offset = LEGACY_HEADER_LENGTH + 4

  if (protobufLen < 0 || protobufLen > MAX_PROTOBUF_SIZE) {
    throw new CodecError(`protobuf length ${protobufLen} out of bounds`)
  }
  const expectedBodyLen = LEGACY_HEADER_LENGTH + 4 + protobufLen
  if (bodyLen !== expectedBodyLen) {
    throw new CodecError(`bodyLen ${bodyLen} does not match expected ${expectedBodyLen}`)
  }
  if (offset + protobufLen !== body.length) {
    throw new CodecError(
      `declared protobuf length ${protobufLen} does not match remaining payload size`
    )
  }

  try {
    return portochat.PortoChatMessage.decode(body.subarray(offset))
  } catch (err) {
    throw new CodecError(`failed to decode protobuf payload: ${(err as Error).message}`)
  }
}
