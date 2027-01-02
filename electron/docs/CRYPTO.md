# Crypto

Every chat message is end-to-end encrypted with MLS (Messaging Layer
Security, [RFC 9420](https://www.rfc-editor.org/rfc/rfc9420)), in channels
and direct conversations. There is no unencrypted mode. The server only
passes on data it can't read. This is the same design as in the Java app on
`master`, and both apps are in the same encrypted groups.

There are two separate layers:

| Layer | Protects from | Code |
|---|---|---|
| End-to-end encryption (MLS) | everybody but the members, including the server | [`src/core/mls/`](../src/core/mls/) |
| Connection encryption (RSA + AES), only over raw TCP | others on the network seeing names, channels and who talks to whom | [`src/main/net/connectionCrypto.ts`](../src/main/net/connectionCrypto.ts) |

## End-to-end encryption

- **Cipher suite**: `MLS_128_DHKEMX25519_AES128GCM_SHA256_Ed25519` (1).
- **Libraries**: [`ts-mls`](https://github.com/LukaJCB/ts-mls) does the
  protocol, and [`@noble/*`](https://paulmillr.com/noble/) the primitives.
  **`ts-mls` has not been audited.** The Java app uses Bouncy Castle.
- **HPKE** is put together in
  [`cipherSuite.ts`](../src/core/mls/cipherSuite.ts) from `@noble` parts, and
  checked against the RFC 9180 test vector. The implementations `ts-mls`
  brings along need `crypto.subtle`, which browsers only offer on secure
  pages. The browser build is served from plain `http://<lan-ip>`, so it
  isn't there.
- Desktop and browser run the same code.

### Who does what

Each channel and each direct conversation has an MLS group.
[`groupManager.ts`](../src/main/server/groupManager.ts) on the server keeps
the group in line with who is in the channel. It can't change a group
itself, so it asks a member to add or remove somebody, one change at a time,
and passes the result on. All other members check it.

[`encryptedChat.ts`](../src/core/mls/encryptedChat.ts) is the client's side,
on top of [`mlsManager.ts`](../src/core/mls/mlsManager.ts). All three are
ports of the Java classes with the same names.

- New keys are used after every change. Somebody who leaves can't read later
  messages, and somebody who joins can't read earlier ones.
- Every message has its own key, which is deleted after use (forward secrecy).
- Messages from just before a change can still be read for a minute.
- The sender's name comes from the signature of a message, never from what
  the server says.
- A direct conversation is left at once if anybody but its two users is in it.
- Messages that can't be decrypted are dropped, with a warning in the console.

### Identity and trust

Each user name has an Ed25519 key, created the first time the name is used.
The first key seen for another user is trusted (trust on first use), for each
login and each server. If a user turns up with another key later:

- They aren't let into groups, and no messages are exchanged with them.
- The app shows a warning. "Check key" shows both keys, and the new one can
  be accepted. Only the key that was shown is accepted.
- In a channel it can take up to a minute after that until they are added,
  and every member has to accept the key for themselves.

Trust on first use can't tell if the server was in between from the start.
**Compare keys once over a channel you trust** to be sure. The 🔑 button
shows your own key, and the member list those of others. The Java app shows
them in the same format.

### Stored keys

The keys have to survive a restart. Others, including Java users, would
otherwise get a warning about a changed key each time. These are stored, and
never any chat content:

- your identity key for each name you used
- the trusted keys of others

| Build | Place |
|---|---|
| Desktop | The `.port-o-chat` folder in your home folder, shared with the Java app. A user name has the same key and trusts the same keys in both. Your identity keys are readable only for your user account (on Windows, files created by this app rely on the permissions of your profile folder). The keys aren't encrypted. |
| Browser | `localStorage` of the page. If the browser blocks that, only in memory. It depends on the address, so the same server under another address or port means a new key. |

If a stored key can't be read, the app shows an error rather than replacing
it. The keys of MLS groups are only in memory.

## Connection encryption

Over raw TCP, a client sends an RSA-2048 public key, and gets an AES-256 key
back (RSA-OAEP with SHA-256). Everything after that is AES-GCM. The client
never goes on without it. Nobody checks who the keys belong to, so it only
helps against passive listeners.

The browser build doesn't have this. Its messages are still end-to-end
encrypted, but user names, channel names, topics and **the join password are
visible on the network**, unless a reverse proxy adds `https://`.

## What this does not protect from

- **Metadata**: the server sees who talks to whom and when, channel names,
  topics, and the size of messages.
- **A server that misbehaves** can drop or delay messages, and decide who is
  asked to join a channel's group. Members show up in MLS with their name,
  but the member list in the app comes from the server.
- **The browser build trusts the server more** than the desktop app does,
  because the server delivers its code. A malicious server, or anybody who
  can change the plain HTTP traffic, could deliver code that leaks messages.
  Use the desktop app if that matters.
- **The devices**: whoever can read the key files or the memory of the app
  can pretend to be the user.
