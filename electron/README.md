# Port-O-Chat (Electron)

A small LAN chat client and server, ported from the original Java/Swing
[port-o-chat](../README.md) to a single Electron app — plus a browser-based
client that joins the exact same server — with end-to-end encryption that
the person running the server cannot break.

It works together with the **Java app** on `master`: both kinds of clients
can join servers of both apps, and chat in the same encrypted channels. Only
the browser client is limited to servers of this app. Versions from before
the Java app's protocol version 2 can't connect, including older versions of
this app. Everybody has to update at the same time.

## Requirements

- Node.js 20+ and npm

## Getting started

```bash
npm install
npm run dev
```

This launches the app with hot reload. A launch screen lets you choose
**Host** (start a server on this machine and connect to it) or **Join**
(connect to a server already running on your network).

### Building a packaged app

```bash
npm run build
```

Produces a packaged desktop binary in `release/` via `electron-builder`
(configured for Windows/macOS/Linux — see the caveat below on what's
actually been verified). This also builds the browser client
(`npm run build:web`, into `out/web/`) first and bundles it into the
package, so a freshly built desktop app can immediately serve it to
browsers the moment you start hosting — see "Browser client" below.

To build or dev-serve just the browser client on its own:

```bash
npm run build:web   # -> out/web/
npm run dev:web      # hot-reloading dev server for the browser client alone
```

### Running the test suite

```bash
npm test          # unit + integration tests (real TCP/WebSocket sockets, no GUI needed)
npm run typecheck
npm run test:java-interop -- <folder>   # against the real Java app, see scripts/java-interop/run.ts
```

## Hosting

Pick **Host**, choose a nickname and a port (defaults to `3456`, matching
the original Java app), and start hosting. The app binds a TCP server on
that port and immediately connects to it as an ordinary client — there is
no separate "server-only, headless" mode; hosting and chatting happen in
the same app window.

**This is LAN-only.** The app shows the LAN IP address(es) other people on
your network should use to join. Port-O-Chat does **not** implement NAT
traversal, relaying, or any form of tunneling — reaching your server from
outside your local network requires manually forwarding the chosen port on
your router, and doing so exposes a chat server without accounts to the
internet. If you don't
know whether you need this, you probably don't want it.

If the chosen port is already in use, hosting fails with a clear error
rather than crashing — pick a different port and try again.

You can set a password for joining. The Java app doesn't support that, so its
users can't join then. They see a message about different versions.

The same port also serves the browser client — see "Browser client" below.

## Joining

Pick **Join**, enter a nickname, the host's address (an IP or hostname) and
port, and connect. The server can be hosted by this app or by the Java app.
Servers of the Java app have no topics and no password.

## Browser client

Hosting also serves a browser-based client on the same port — anyone on
your LAN can open `http://<the-address-shown-when-hosting>:<port>/` in a
regular browser tab and join, no install required. It's the same UI, the
same protocol, and the same end-to-end encryption as the desktop app. But it
is less private, because the page itself comes from the server over plain
HTTP (see [docs/CRYPTO.md](docs/CRYPTO.md)). The one thing a
browser tab can never do is **host** — that's not a missing feature, a web
page can't bind a listening socket for others to connect to, so the
browser build only ever offers Join.

A browser tab can only join the server that served its page — typing a
different address into the Join screen from a browser is rejected as a
security measure (see PORTING-NOTES.md). If the build hasn't been produced
yet (`npm run build:web`), navigating there shows a page explaining that
instead of an error.

## Encryption

All messages in channels and direct conversations are end-to-end encrypted
with MLS, a standard for encrypted group chat. The library for it, `ts-mls`,
has not been audited.

**Compare keys to be sure that nobody is in between.** Click the 🔑 icon to
see your own key, or a member of a channel to see theirs, and compare them
over a channel you trust (in person, a phone call). If somebody has another
key than before, you see a warning, and no messages are exchanged with them
until you accept the new key. That happens when they use another computer or
browser, but also if somebody else took their name.

Full details, including exactly what this does and does not protect against,
are in [docs/CRYPTO.md](docs/CRYPTO.md).

## No-persistence guarantee

**Your messages are never written to disk, logged, or cached.** They are only
in memory and disappear the moment the app closes.

The app only saves this between launches:

- `config.json` in its `userData` folder (in dev mode,
  `%APPDATA%/port-o-chat-electron` on Windows): window size, your last
  nickname, and the last host and port
- `.port-o-chat` in your home folder: your encryption keys, and the keys of
  the users you chatted with. They contain the names of those users and the
  servers' addresses. The Java app uses the same files, so you have the same
  key in both. Delete the folder to start over, but others will then get a
  warning about your new key.

The browser client keeps the nickname and the keys in `localStorage`.

## Verifying this build yourself

The automated test suite (`npm test`) exercises the networking, protocol,
and crypto layers thoroughly with real TCP sockets — no GUI required. What
it can't cover is the actual UI. To check that by hand:

1. `npm run build:web` once, then `npm run dev` (or run the packaged build
   from `release/`, which already includes the browser build).
2. Open a second instance of the app (`npm run dev` again, or launch the
   packaged exe a second time).
3. In the first window, **Host** on a port of your choice; in the second,
   **Join** at `127.0.0.1` on that same port.
4. Open `http://127.0.0.1:<port>/` in an actual browser tab as a third
   participant — confirm the Launch screen offers Join only (no Host), and
   that it joins correctly alongside the two desktop windows.
5. Create a channel, send messages from all three participants, and confirm
   that they show up everywhere, with the 🔒 badge.
6. Have the browser tab leave the channel. Messages sent afterward should
   still work for whoever's left.
7. Kill the **hosting** window's process (or just close it) and confirm the
   other window(s)/tab show a clean "disconnected" state rather than
   hanging or crashing.

## Not implemented (by design)

Accounts/registration, message history or replay on join, file transfer,
voice/video, mobile builds, NAT traversal/relaying, TLS/`wss://`,
and joining a different server than the one that served the browser client's page are
all explicit non-goals — see
[docs/PORTING-NOTES.md](docs/PORTING-NOTES.md) for the full reasoning.

## Documentation

- [docs/PROTOCOL.md](docs/PROTOCOL.md) — framing, connecting, and this app's extensions
- [docs/CRYPTO.md](docs/CRYPTO.md) — encryption, stored keys, and what they don't protect from
- [docs/PORTING-NOTES.md](docs/PORTING-NOTES.md) — what mapped cleanly from the Java app, what changed, what was dropped
