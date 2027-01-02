// Shared, dependency-free constants. Safe to import from the renderer —
// no Node/crypto/protobuf runtime code belongs in this file or this folder.

/** Hard ceiling imposed by the wire format's uint16 outer length prefix. */
export const MAX_FRAME_SIZE = 65535

/** Java DefaultData header: 1 (msgType) + 4 (bodyLen) + 8 (timestamp). */
export const LEGACY_HEADER_LENGTH = 13

/** Connection encryption adds 4 (IV length) + 12 (IV) + 4 (data length) + 16 (tag). */
const TRANSPORT_ENCRYPTION_OVERHEAD = 36

/** The largest protobuf message that fits in a frame: flag + header + length + encryption. */
export const MAX_PROTOBUF_SIZE =
  MAX_FRAME_SIZE - 1 - LEGACY_HEADER_LENGTH - 4 - TRANSPORT_ENCRYPTION_OVERHEAD

/** Must match Settings.PROTOCOL_VERSION of the Java app. */
export const PROTOCOL_VERSION = 2
/** Version of this app's additions to the protocol (topics, join password). Java peers have none. */
export const EXTENSIONS_VERSION = 1

// Same limits as the Java app's Settings.java. Both count UTF-16 code units.
export const MAX_MESSAGE_TEXT_LENGTH = 2048
export const MAX_NICKNAME_LENGTH = 24
/** Including the leading #. */
export const MAX_CHANNEL_NAME_LENGTH = 25
/** What the Java app's input fields accept. Names of others can have any character. */
export const NAME_RULE = 'letters A-Z, digits and _'
export const MAX_CHANNEL_TOPIC_LENGTH = 200

export const DEFAULT_SERVER_PORT = 3456

/** Path the WebSocket upgrade is accepted on, when HostServer demuxes a connection to HTTP instead of raw TCP. */
export const WS_PATH = '/ws'
