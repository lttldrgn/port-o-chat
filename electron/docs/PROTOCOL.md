# Protocol

This app speaks protocol version 2 of the Java app on `master`, plus a few
extensions. Clients and servers of both apps work together in any
combination. Older versions of either app can't connect.

- Schema: [`proto/portochat.proto`](../proto/portochat.proto). It is the Java
  app's, and its comments describe every message. Additions of this app are
  marked `Extension:`.
- Framing: [`src/core/framing.ts`](../src/core/framing.ts),
  [`src/core/codec.ts`](../src/core/codec.ts)

If the Java app changes its schema, copy the changes over. The extensions
use numbers from 100 up, so they don't collide.

## Transport

One port carries everything, and `src/main/net/hostServer.ts` tells it apart
by the first byte:

- **Raw TCP** (first byte `0x00`): the Java app, and this app's desktop client.
- **HTTP** (anything else): the browser build's files, and its **WebSocket**
  on `/ws`. Each binary WebSocket message carries the same frames, including
  the length.

A WebSocket is only accepted from a page with the same origin, or from a
client that sends no `Origin`.

## Frames

Integers are big-endian:

```
[uint16 length]            of everything below, at most 65535
  [uint8 flag]             0 = plain, 1 = encrypted
  plain:
    [uint8 type]           always 0
    [int32 bodyLength]     13 + 4 + the protobuf's length
    [int64 time]           epoch milliseconds, not used
    [int32 protobufLength]
    [protobuf]             PortoChatMessage
  encrypted:
    [int32 ivLength] [iv]                  12 bytes
    [int32 dataLength] [data and GCM tag]  the plain part from "type" on
```

Malformed frames close the connection. A frame with the wrong flag for the
state of the connection is ignored, like in the Java app.

## Connecting

```
client                                server
Hello{version, extensions}       ->
SetUserPublicKey                 ->                            (TCP only)
                                 <-   Hello{version, extensions}
                                 <-   SetServerSharedKey       (TCP only)
ServerKeyAccepted                ->                            (TCP only)
---------------- encrypted from here on, over TCP ----------------
SetJoinPassword                  ->       (if the server has extensions)
                                 <-   passwordAccepted | IncorrectPassword
SetUserName                      ->
                                 <-   userNameSet{name, id} | UserNameInUse
                                                            | InvalidUserName
UserList                         ->
KeyPackageUpload                 ->
```

The server answers a first message that isn't a `Hello` with its version
with an `IncompatibleVersion` error, and closes the connection. It ignores
everything else from clients without a name, and doesn't tell them anything.

## Chat

See the comments in the schema for the messages that manage the encrypted
groups (`KeyPackageUpload` to `RejoinGroup`), and [CRYPTO.md](CRYPTO.md) for
what they are for. A `ChatMessage` carries an MLS message with a
`ChatContent` in it. The server fills in the sender and destination.

If a user changes its name, the server tells the others that the user
disconnected and came back with the same id, and that it joined its channels
again. Clients need no extra support for that, including Java clients. (The
Java server tells nobody.)

## Extensions

`Hello.extensions` is 1 for this app, and 0 for the Java app.

| Extension | Notes |
|---|---|
| `ChannelTopic` (100) | Only the channel's creator can set it (`NotAuthorized` otherwise). Sent to everybody. |
| `ChannelAdded.creatorId`, `ChannelList.channelMeta` | The creator and topic of channels. |
| `SetJoinPassword`, `passwordAccepted`, `IncorrectPassword` | Join password. |

With a Java peer:

- Java users don't see topics. Channels on a Java server have none.
- A Java client can't join a server with a password. It gets
  `IncompatibleVersion`, the closest error it knows, so it tells the user
  that client and server have different versions.
- A password entered for a Java server is ignored, and not sent.

## Limits

Same as in the Java app: names 24 characters, channels 25 including the `#`,
messages 2048. Topics are cut off at 200.

## Server state

Only in memory: users, channels and encrypted groups, in
`src/main/server/`. Channels are created by the first join, and removed when
the last member leaves. Clients are pinged every 60 seconds, and dropped
after 3 minutes without an answer.
